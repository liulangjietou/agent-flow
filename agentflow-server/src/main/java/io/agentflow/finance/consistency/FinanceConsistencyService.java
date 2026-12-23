package io.agentflow.finance.consistency;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.agentflow.approval.model.ApplicationStatus;
import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import io.agentflow.expense.reporting.ExpenseReportQueryParameters;
import io.agentflow.expense.reporting.ExpenseReportScope;
import io.agentflow.finance.FinanceConsistency;
import io.agentflow.finance.FinanceConsistency.Kind;
import io.agentflow.finance.FinanceConsistency.Reason;
import io.agentflow.finance.FinanceConsistency.Stage;
import io.agentflow.finance.consistency.mapper.FinanceConsistencyMapper;
import io.agentflow.mybatis.SqlRow;
import io.agentflow.observability.DiagnosticContext;
import io.agentflow.procurement.JdbcProcurementPayableReservationRepository;
import io.agentflow.procurement.ProcurementPaymentService;
import io.agentflow.common.CurrentActor;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 跨审批、占用和付款核对单据。事实分属多个聚合，由应用服务在同一快照内读取后交给领域规则归类。
 * 全程只读：不查询外部系统，也不释放、付款或重试；处理仍在原单据的财务入口进行。
 * @author owlzhangfq@gmail.com
 */
@Service
public class FinanceConsistencyService {
    private static final Logger LOG = LoggerFactory.getLogger(FinanceConsistencyService.class);
    /** 单类单据一次最多核对的数量；超出时要求缩小日期，不返回看似完整的部分结果。 */
    static final int MAX_CANDIDATES = 1000;

    private final CurrentActor actors;
    private final FinanceConsistencyMapper sqlMapper;
    private final ProcurementPaymentService procurements;
    private final JdbcProcurementPayableReservationRepository reservations;
    private final ExpenseReportScope expenses;
    private final Duration attentionAfter;

    /** 提醒时限只影响“已超过”标记，不改变结论，也不触发处理。 */
    public FinanceConsistencyService(CurrentActor actors, FinanceConsistencyMapper sqlMapper, ProcurementPaymentService procurements,
            JdbcProcurementPayableReservationRepository reservations, ExpenseReportScope expenses,
            @Value("${agentflow.finance-consistency.attention-after:PT24H}") Duration attentionAfter) {
        if (attentionAfter.isNegative() || attentionAfter.isZero()) throw new IllegalArgumentException("agentflow.finance-consistency.attention-after must be positive");
        this.actors = actors; this.sqlMapper = sqlMapper; this.procurements = procurements; this.reservations = reservations;
        this.expenses = expenses; this.attentionAfter = attentionAfter;
    }

    /** 日期为当前轮次的提交日，与财务报表相同。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Result check(ExpenseReportQueryParameters.Query query, Instant now) {
        String tenant = actors.actor().tenantId();
        var start = Timestamp.from(query.start()); var end = Timestamp.from(query.end());
        var procurementRows = bounded(sqlMapper.procurements(tenant, start, end, MAX_CANDIDATES + 1));
        var expenseRows = bounded(sqlMapper.expenses(tenant, start, end, MAX_CANDIDATES + 1));
        var items = new ArrayList<Item>(); boolean incomplete = false;
        for (var row : procurementRows) {
            var subject = Subject.of(Source.PROCUREMENT_PAYMENT, row);
            try { if (procurementReadable(subject)) items.addAll(procurement(tenant, subject, row, now)); }
            catch (DomainException | IllegalArgumentException | IllegalStateException failure) { unreadable(tenant, subject, failure); incomplete = true; }
        }
        for (var row : expenseRows) {
            var subject = Subject.of(Source.EXPENSE, row);
            try { if (expensePayable(subject)) expense(subject, row, now).ifPresent(items::add); }
            catch (DomainException | IllegalArgumentException | IllegalStateException failure) { unreadable(tenant, subject, failure); incomplete = true; }
        }
        return new Result(now, query.from().toString(), query.to().toString(), attentionAfter.toSeconds(), incomplete, items);
    }

    private static List<SqlRow> bounded(List<SqlRow> rows) {
        if (rows.size() > MAX_CANDIDATES) throw new DomainException(ErrorCode.FINANCE_CONSISTENCY_RANGE_TOO_LARGE, "Too many open financial documents in the selected submission dates; choose a shorter range");
        return rows;
    }

    /** 沿用采购原轮次的读取权限；没有提交轮次时只有申请人能读，与原页面一致。 */
    private boolean procurementReadable(Subject subject) {
        try { procurements.read(subject.id(), subject.round()); return true; }
        catch (DomainException failure) {
            if (failure.is(ErrorCode.FORBIDDEN) || failure.is(ErrorCode.NOT_FOUND)) return false;
            throw failure;
        }
    }

    /** 报销沿用财务报表的可读范围；应付为零的报销不需要付款。 */
    private boolean expensePayable(Subject subject) {
        return expenses.expense(subject.id(), subject.round()).filter(value -> value.view().financialRound().payable() == null
                || value.view().financialRound().payable().value().signum() != 0).isPresent();
    }

    private List<Item> procurement(String tenant, Subject subject, SqlRow row, Instant now) {
        var found = new ArrayList<Item>();
        Integer reserved = row.getObject("reservation_round", Integer.class); var reservationId = uuid(row, "reservation_id");
        var occupancy = FinanceConsistency.occupancy(new FinanceConsistency.Occupancy(subject.status(), subject.round(), reserved,
                reservationId == null || bound(tenant, subject), row.getInt("ended") == 1));
        occupancy.ifPresent(reason -> found.add(item(subject, reason, reserved == null ? subject.submittedAt() : instant(row, "held_at"), now, null, reservationId, null, reserved)));
        var authorization = uuid(row, "authorization_id");
        var operations = new ArrayList<Operation>();
        add(operations, Stage.HOLD, authorization, row, "hold_status", "hold_at");
        add(operations, Stage.PAYMENT, authorization, row, "payment_status", "payment_at");
        add(operations, Stage.SETTLEMENT, uuid(row, "settlement_id"), row, "settlement_status", "settlement_at");
        payment(subject, authorization, instant(row, "authorized_at"), operations, row.getInt("ended") == 1, now).ifPresent(found::add);
        return found;
    }

    private Optional<Item> expense(Subject subject, SqlRow row, Instant now) {
        var authorization = uuid(row, "authorization_id"); var operations = new ArrayList<Operation>();
        add(operations, Stage.PAYMENT, authorization, row, "payment_status", "payment_at");
        return payment(subject, authorization, instant(row, "authorized_at"), operations, false, now);
    }

    /** 任一阶段有矛盾结果都要列出；否则由最后一个已开始的阶段说明当前进展。 */
    private Optional<Item> payment(Subject subject, UUID authorization, Instant authorizedAt, List<Operation> operations, boolean ended, Instant now) {
        for (var operation : operations) {
            if (FinanceConsistency.operation(operation.stage(), operation.status()) == Reason.EXTERNAL_CONFLICT) return Optional.of(item(subject, Reason.EXTERNAL_CONFLICT, now, operation));
        }
        if (ended) return Optional.empty();
        var decision = FinanceConsistency.authorization(subject.status(), authorization != null);
        if (decision.isPresent()) return Optional.of(item(subject, decision.get(), authorization == null ? subject.completedAt() : authorizedAt, now, null, authorization, null, null));
        if (authorization == null) return Optional.empty();
        if (operations.isEmpty()) return Optional.of(item(subject, Reason.AWAITING_CASHIER, authorizedAt, now, null, authorization, null, null));
        var current = operations.get(operations.size() - 1);
        return Optional.of(item(subject, FinanceConsistency.operation(current.stage(), current.status()), now, current));
    }

    /** 仓储会核对占用列与原冻结内容；读不出或申请不同都说明绑定已损坏。 */
    private boolean bound(String tenant, Subject subject) {
        try {
            return reservations.active(tenant, subject.id()).filter(value -> value.source().applicationId().equals(subject.applicationId())).isPresent();
        } catch (DomainException | IllegalArgumentException | IllegalStateException failure) {
            unreadable(tenant, subject, failure); return false;
        }
    }

    private static void unreadable(String tenant, Subject subject, RuntimeException failure) {
        try (var scope = DiagnosticContext.forBusiness(tenant, subject.businessNo(), null, null).open()) {
            LOG.error("Finance consistency evidence is unreadable, errorCode={}, source={}", ErrorCode.FINANCE_CONSISTENCY_EVIDENCE_UNREADABLE, subject.source(), failure);
        }
    }

    private Item item(Subject subject, Reason reason, Instant now, Operation operation) {
        return item(subject, reason, operation.updatedAt(), now, operation.stage(), operation.id(), operation.status(), null);
    }
    private Item item(Subject subject, Reason reason, Instant since, Instant now, Stage stage, UUID operationId, String operationStatus, Integer reservedRound) {
        // 不一致需要立即核查，不参与等待时限。
        Instant attentionAt = reason.kind() == Kind.MISMATCH || since == null ? null : since.plus(attentionAfter);
        return new Item(subject.source() + ":" + subject.id() + ":" + reason, reason.kind(), reason, subject.source(), subject.id(), subject.applicationId(), subject.businessNo(), subject.title(),
                subject.status(), subject.round(), reservedRound, stage, operationId, operationStatus, since, attentionAt, attentionAt != null && !attentionAt.isAfter(now));
    }
    private static void add(List<Operation> operations, Stage stage, UUID id, SqlRow row, String status, String at) {
        if (row.getString(status) != null) operations.add(new Operation(stage, id, row.getString(status), instant(row, at)));
    }
    private static UUID uuid(SqlRow row, String column) { return row.getString(column) == null ? null : UUID.fromString(row.getString(column)); }
    private static Instant instant(SqlRow row, String column) { return row.getTimestamp(column) == null ? null : row.getTimestamp(column).toInstant(); }

    /**
     * 原单据标识与当前轮次，不含金额、供应商和账户。
     * @author owlzhangfq@gmail.com
     */
    private record Subject(Source source, UUID id, UUID applicationId, String businessNo, String title, ApplicationStatus status, Integer round, Instant submittedAt, Instant completedAt) {
        private static Subject of(Source source, SqlRow row) {
            return new Subject(source, uuid(row, "id"), uuid(row, "application_id"), row.getString("business_no"), row.getString("title"), ApplicationStatus.valueOf(row.getString("status")),
                    row.getObject("submitted_round", Integer.class), instant(row, "submitted_at"), instant(row, "completed_at"));
        }
    }
    /**
     * 已保存的外部操作状态。
     * @author owlzhangfq@gmail.com
     */
    private record Operation(Stage stage, UUID id, String status, Instant updatedAt) { }
    /**
     * 单据来源决定使用哪一套原读取权限。
     * @author owlzhangfq@gmail.com
     */
    public enum Source { PROCUREMENT_PAYMENT, EXPENSE }
    /**
     * incomplete 表示有单据的证据读取失败而没有列出，不能据此认为全部正常。
     * @author owlzhangfq@gmail.com
     */
    public record Result(Instant observedAt, String from, String to, long attentionAfterSeconds, boolean incomplete, List<Item> items) { }
    /**
     * 预期与观察事实以轮次、状态和原操作号给出；operationId 在占用类结论中为占用编号。
     * @author owlzhangfq@gmail.com
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Item(String key, Kind kind, Reason reason, Source source, UUID businessId, UUID applicationId, String businessNo, String title, ApplicationStatus applicationStatus,
                       Integer roundNo, Integer reservedRoundNo, Stage stage, UUID operationId, String operationStatus, Instant since, Instant attentionAt, boolean overdue) { }
}
