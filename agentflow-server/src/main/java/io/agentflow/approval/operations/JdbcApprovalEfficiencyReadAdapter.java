package io.agentflow.approval.operations;

import io.agentflow.approval.RoundOrganizationSearchParameters;
import io.agentflow.approval.history.JdbcSubmissionHistoryGapQuery;
import io.agentflow.approval.operations.mapper.ApprovalEfficiencyMapper;
import io.agentflow.approval.operations.mapper.ApprovalEfficiencyMapper.Dimension;
import io.agentflow.approval.operations.mapper.ApprovalEfficiencyMapper.Scope;
import io.agentflow.mybatis.SqlRow;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 在数据库中聚合轮次与节点办理，决定记录取自含归档的审计视图，归档不改变结果。
 * @author owlzhangfq@gmail.com
 */
@Repository
public class JdbcApprovalEfficiencyReadAdapter implements ApprovalEfficiencyReadPort {
    private static final int GROUP_LIMIT = 50;
    private static final int PAGE_SIZE = 20;
    private static final int LAST_ROUND_GROUP = 3;
    private final ApprovalEfficiencyMapper sqlMapper;
    private final JdbcSubmissionHistoryGapQuery historyGaps;

    /** 历史缺口与审批运营报告使用同一查询。 */
    public JdbcApprovalEfficiencyReadAdapter(ApprovalEfficiencyMapper sqlMapper, JdbcSubmissionHistoryGapQuery historyGaps) {
        this.sqlMapper = sqlMapper; this.historyGaps = historyGaps;
    }

    @Override
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Report read(String tenantId, ApprovalOperationsReadPort.Query query, Instant generatedAt) {
        var scope = new Scope(tenantId, false, query.fromInclusive().atOffset(ZoneOffset.UTC), query.toExclusive().atOffset(ZoneOffset.UTC),
                query.processKey(), query.definitionVersion(), pattern(query.organization()));
        var versions = sqlMapper.rounds(scope, Dimension.VERSION, GROUP_LIMIT + 1).stream()
                .map(row -> new VersionSpan(row.getString("process_key"), row.getLong("definition_version"), span(row))).toList();
        var organizations = sqlMapper.rounds(scope, Dimension.ORGANIZATION, GROUP_LIMIT + 1).stream()
                .map(row -> new OrganizationSpan(row.getString("legal_entity"), row.getString("department"), span(row))).toList();
        var roundNumbers = sqlMapper.rounds(scope, Dimension.ROUND_NUMBER, LAST_ROUND_GROUP).stream()
                .map(row -> new RoundNumberSpan(row.getInt("round_number"), row.getInt("round_number") == LAST_ROUND_GROUP, span(row))).toList();
        var nodes = sqlMapper.nodes(scope, GROUP_LIMIT + 1).stream().map(JdbcApprovalEfficiencyReadAdapter::node).toList();
        return new Report(generatedAt, query.from(), query.to(), "UTC", query.processKey(), query.definitionVersion(), query.organization(),
                span(sqlMapper.rounds(scope, Dimension.TOTAL, 1).get(0)), head(versions, GROUP_LIMIT), versions.size() > GROUP_LIMIT,
                head(organizations, GROUP_LIMIT), organizations.size() > GROUP_LIMIT, roundNumbers, head(nodes, GROUP_LIMIT), nodes.size() > GROUP_LIMIT,
                sqlMapper.unverifiedRounds(scope), historyGaps.count(tenantId, query.processKey(), query.definitionVersion()),
                backlog(current(tenantId, query.processKey(), query.definitionVersion(), query.organization()), generatedAt));
    }

    @Override
    @Transactional(readOnly = true)
    public WaitingPage waiting(String tenantId, WaitingQuery query, Instant generatedAt) {
        var rows = sqlMapper.waitingApprovals(current(tenantId, query.processKey(), query.definitionVersion(), query.organization()), query.nodeId(),
                query.afterStartedAt() == null ? null : Timestamp.from(query.afterStartedAt()), query.afterId(), PAGE_SIZE + 1).stream().map(row -> {
                    Instant started = row.getTimestamp("started").toInstant();
                    return new WaitingApproval(row.getString("application_id"), row.getString("business_no"), row.getString("title"), row.getInt("round_no"),
                            started, Math.max(0, Duration.between(started, generatedAt).getSeconds()), row.getLong("waiting"));
                }).toList();
        return new WaitingPage(generatedAt, head(rows, PAGE_SIZE), rows.size() > PAGE_SIZE);
    }

    private Backlog backlog(Scope scope, Instant now) {
        var rows = sqlMapper.waitingNodes(scope, Timestamp.from(now), GROUP_LIMIT + 1);
        if (rows.isEmpty()) return new Backlog(0, 0, 0, List.of(), false);
        // 全部暂停的节点没有等待时长，只进入暂停合计。
        var nodes = rows.stream().filter(row -> row.getLong("approvals") > 0).map(row -> new WaitingNode(row.getString("process_key"), row.getLong("definition_version"),
                row.getString("node_id"), row.getString("node_name"), row.getLong("approvals"), row.getLong("tasks"), seconds(row, "p50"), seconds(row, "p90"),
                row.getTimestamp("oldest").toInstant(), seconds(row, "oldest_seconds"))).toList();
        var first = rows.get(0);
        return new Backlog(first.getLong("total_approvals"), first.getLong("total_tasks"), first.getLong("total_paused"), head(nodes, GROUP_LIMIT), nodes.size() > GROUP_LIMIT);
    }

    private static Scope current(String tenantId, String processKey, Long version, String organization) {
        return new Scope(tenantId, true, null, null, processKey, version, pattern(organization));
    }

    /** 与待办和运营报告使用同一套名称转义。 */
    private static String pattern(String organization) {
        var values = new ArrayList<Object>();
        RoundOrganizationSearchParameters.append(values, organization);
        return values.isEmpty() ? null : (String) values.get(0);
    }

    private static RoundSpan span(SqlRow row) {
        return new RoundSpan(row.getLong("rounds"), row.getLong("samples"), seconds(row, "p50"), seconds(row, "p90"), row.getLong("returned"),
                row.getLong("rejected"), row.getLong("terminated"), row.getLong("in_approval"), row.getLong("invalid_timing"));
    }

    private static NodeSpan node(SqlRow row) {
        long visits = row.getLong("visits"), applications = row.getLong("applications");
        return new NodeSpan(row.getString("process_key"), row.getLong("definition_version"), row.getString("node_id"), row.getString("node_name"), visits, applications,
                visits - applications, row.getLong("samples"), seconds(row, "p50"), seconds(row, "p90"), row.getLong("unfinished"), row.getLong("terminated"),
                row.getLong("unrecorded"), row.getLong("invalid_timing"));
    }

    private static Long seconds(SqlRow row, String column) {
        var value = row.getBigDecimal(column);
        return value == null ? null : value.setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    private static <T> List<T> head(List<T> rows, int limit) { return List.copyOf(rows.subList(0, Math.min(rows.size(), limit))); }
}
