package io.agentflow.finance;

import io.agentflow.approval.model.ApplicationStatus;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;

/**
 * 审批、应付占用与外部付款是否对得上的确定性规则。只归类已保存的事实，不释放占用，也不产生任何资金操作。
 * @author owlzhangfq@gmail.com
 */
public final class FinanceConsistency {
    private static final Set<ApplicationStatus> STOPPED = EnumSet.of(ApplicationStatus.REJECTED, ApplicationStatus.CANCELLED, ApplicationStatus.REVOKED);
    /** 退回、撤回和批准都按规则保留原占用，直到重提替换、作废或结算完成。 */
    private static final Set<ApplicationStatus> RETAINING = EnumSet.of(ApplicationStatus.IN_APPROVAL, ApplicationStatus.RETURNED, ApplicationStatus.WITHDRAWN, ApplicationStatus.APPROVED);

    private FinanceConsistency() { }

    /**
     * 等待授权与处理中属于正常过程；待处理是外部已给出未办成的明确结论。
     * @author owlzhangfq@gmail.com
     */
    public enum Kind { MISMATCH, UNKNOWN_RESULT, ACTION_REQUIRED, PROCESSING, WAITING_AUTHORIZATION }

    /**
     * 每个原因固定属于一种结论。
     * @author owlzhangfq@gmail.com
     */
    public enum Reason {
        RESERVATION_NOT_RELEASED(Kind.MISMATCH), RESERVATION_ROUND_MISMATCH(Kind.MISMATCH), RESERVATION_BINDING_MISMATCH(Kind.MISMATCH), RESERVATION_MISSING(Kind.MISMATCH),
        AUTHORIZED_AFTER_STOP(Kind.MISMATCH), EXTERNAL_CONFLICT(Kind.MISMATCH),
        RESULT_UNKNOWN(Kind.UNKNOWN_RESULT), RESULT_NOT_FOUND(Kind.UNKNOWN_RESULT),
        ATTEMPT_ENDED(Kind.ACTION_REQUIRED), PAYMENT_REVERSED(Kind.ACTION_REQUIRED),
        EXTERNAL_PROCESSING(Kind.PROCESSING), AWAITING_CASHIER(Kind.PROCESSING), AWAITING_SETTLEMENT(Kind.PROCESSING), AWAITING_LOCAL_COMPLETION(Kind.PROCESSING),
        AUTHORIZATION_PENDING(Kind.WAITING_AUTHORIZATION);

        private final Kind kind;
        Reason(Kind kind) { this.kind = kind; }
        /** 展示与筛选使用的结论。 */
        public Kind kind() { return kind; }
    }

    /**
     * 资金链路的先后阶段，后一阶段存在时由它决定当前结论。
     * @author owlzhangfq@gmail.com
     */
    public enum Stage { HOLD, PAYMENT, SETTLEMENT }

    /**
     * 当前轮次与未结束占用的关系。submittedRound 为空表示从未提交；ended 表示本轮占用已随结算或调整正常结束。
     * @author owlzhangfq@gmail.com
     */
    public record Occupancy(ApplicationStatus status, Integer submittedRound, Integer activeRound, boolean bound, boolean ended) { }

    /** 先核对占用属于谁，再核对是否应当存在。 */
    public static Optional<Reason> occupancy(Occupancy facts) {
        if (facts.activeRound() == null) {
            return RETAINING.contains(facts.status()) && facts.submittedRound() != null && !facts.ended() ? Optional.of(Reason.RESERVATION_MISSING) : Optional.empty();
        }
        if (!facts.bound() || facts.submittedRound() == null) return Optional.of(Reason.RESERVATION_BINDING_MISMATCH);
        if (STOPPED.contains(facts.status())) return Optional.of(Reason.RESERVATION_NOT_RELEASED);
        return facts.activeRound().equals(facts.submittedRound()) ? Optional.empty() : Optional.of(Reason.RESERVATION_ROUND_MISMATCH);
    }

    /** 停止的单据仍有生效授权属于不一致；没有授权只说明还在等待，不是故障。 */
    public static Optional<Reason> authorization(ApplicationStatus status, boolean authorized) {
        if (authorized) return STOPPED.contains(status) ? Optional.of(Reason.AUTHORIZED_AFTER_STOP) : Optional.empty();
        return status == ApplicationStatus.APPROVED ? Optional.of(Reason.AUTHORIZATION_PENDING) : Optional.empty();
    }

    /** 状态名取自原操作；出现尚不认识的状态时按结果未知处理，不能当作已办成。 */
    public static Reason operation(Stage stage, String status) {
        return switch (status) {
            case "RECONCILING" -> Reason.EXTERNAL_CONFLICT;
            case "NOT_FOUND" -> Reason.RESULT_NOT_FOUND;
            case "QUEUED", "RESERVING", "CHECKING", "SENDING", "SETTLING" -> Reason.EXTERNAL_PROCESSING;
            case "REJECTED", "FAILED", "EXPIRED", "VOIDED" -> Reason.ATTEMPT_ENDED;
            case "REVERSED" -> Reason.PAYMENT_REVERSED;
            case "HELD" -> stage == Stage.HOLD ? Reason.AWAITING_CASHIER : Reason.RESULT_UNKNOWN;
            case "SUCCEEDED" -> stage == Stage.PAYMENT ? Reason.AWAITING_SETTLEMENT : Reason.RESULT_UNKNOWN;
            case "SETTLED" -> stage == Stage.SETTLEMENT ? Reason.AWAITING_LOCAL_COMPLETION : Reason.RESULT_UNKNOWN;
            default -> Reason.RESULT_UNKNOWN;
        };
    }
}
