package io.agentflow.approval.operations;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 在审申请的确定性诊断规则：只根据已核对的事实归类，不推测，也不改变任何审批状态。
 * 规则放在领域层，列表查询和后续的解释说明共用同一结论。
 * @author owlzhangfq@gmail.com
 */
public final class ApprovalDiagnosis {
    private ApprovalDiagnosis() { }

    /**
     * WAITING 是正常等待，其余类型需要管理员关注。
     * @author owlzhangfq@gmail.com
     */
    public enum Kind { NO_APPROVER, OVERDUE, STATE_MISMATCH, UNVERIFIED, WAITING }

    /**
     * 每个原因固定归属一种类型，避免同一事实在不同入口得出不同结论。
     * @author owlzhangfq@gmail.com
     */
    public enum Reason {
        ASSIGNEE_INELIGIBLE(Kind.NO_APPROVER), NO_CANDIDATE(Kind.NO_APPROVER), CANDIDATES_INELIGIBLE(Kind.NO_APPROVER), RESPONSIBILITY_EXCLUDED(Kind.NO_APPROVER),
        TASK_OVERDUE(Kind.OVERDUE),
        ROUND_MISSING(Kind.STATE_MISMATCH), ROUND_ENDED(Kind.STATE_MISMATCH), INSTANCE_MISSING(Kind.STATE_MISMATCH), INSTANCE_MISBOUND(Kind.STATE_MISMATCH),
        PARENT_ENDED(Kind.STATE_MISMATCH), CHILDREN_ENDED(Kind.STATE_MISMATCH), TIMER_FAILED(Kind.STATE_MISMATCH), SERVICE_REJECTED(Kind.STATE_MISMATCH),
        DIRECTORY_UNRESOLVED(Kind.UNVERIFIED), PROXY_MAY_ACT(Kind.UNVERIFIED), SERVICE_UNKNOWN(Kind.UNVERIFIED), NO_KNOWN_ACTIVITY(Kind.UNVERIFIED), EVIDENCE_UNREADABLE(Kind.UNVERIFIED),
        PAUSED(Kind.WAITING), TIMER(Kind.WAITING), EVENT(Kind.WAITING), SERVICE_TASK(Kind.WAITING), CHILD_PROCESS(Kind.WAITING);

        private final Kind kind;
        Reason(Kind kind) { this.kind = kind; }
        /** 展示与筛选使用的类型。 */
        public Kind kind() { return kind; }
    }

    /**
     * 只指向已有的处置入口；真正执行时由原用例重新核对身份、版本与状态。
     * @author owlzhangfq@gmail.com
     */
    public enum Action { REASSIGN, URGE, INSTANCE_CONTROL }

    /**
     * 一张未完成人工任务的办理事实。eligible 是目录确认有效的人员，allowed 还排除了职责冲突。
     * @author owlzhangfq@gmail.com
     */
    public record TaskFacts(String assignee, boolean candidatesDeclared, boolean directoryResolved, List<String> eligible, List<String> allowed,
                            boolean proxyActive, Instant dueAt) { }

    /**
     * 有人能办时只看期限；无人能办时说明实际失效原因。目录无法列全人员时不能断言无人可办。
     * 名单为空和“没有可改派目标”是两回事，后者不参与判断。
     */
    public static Optional<Reason> task(TaskFacts facts, Instant now) {
        if (!facts.allowed().isEmpty()) {
            return facts.dueAt() != null && !facts.dueAt().isAfter(now) ? Optional.of(Reason.TASK_OVERDUE) : Optional.empty();
        }
        if (facts.assignee() == null && !facts.candidatesDeclared()) return Optional.of(Reason.NO_CANDIDATE);
        if (!facts.directoryResolved()) return Optional.of(Reason.DIRECTORY_UNRESOLVED);
        if (!facts.eligible().isEmpty()) return Optional.of(facts.proxyActive() ? Reason.PROXY_MAY_ACT : Reason.RESPONSIBILITY_EXCLUDED);
        return Optional.of(facts.assignee() != null ? Reason.ASSIGNEE_INELIGIBLE : Reason.CANDIDATES_INELIGIBLE);
    }

    /**
     * 申请仍在审时，本轮次与绑定实例的核对事实。
     * @author owlzhangfq@gmail.com
     */
    public record InstanceFacts(boolean roundFound, boolean roundInApproval, boolean parentInApproval, boolean instanceFound, boolean bound, boolean suspended) { }

    /** 返回值非空时不再判断任务：状态本身不成立或已暂停，任务名单没有意义。 */
    public static Optional<Reason> instance(InstanceFacts facts) {
        if (!facts.roundFound()) return Optional.of(Reason.ROUND_MISSING);
        if (!facts.roundInApproval()) return Optional.of(Reason.ROUND_ENDED);
        if (!facts.instanceFound()) return Optional.of(Reason.INSTANCE_MISSING);
        if (!facts.bound()) return Optional.of(Reason.INSTANCE_MISBOUND);
        if (!facts.parentInApproval()) return Optional.of(Reason.PARENT_ENDED);
        return facts.suspended() ? Optional.of(Reason.PAUSED) : Optional.empty();
    }

    /** 没有人工任务也没有已知等待时，子流程已全部结束是可说明的不一致，否则只能标为待核实。 */
    public static Reason idle(int calledChildren) { return calledChildren > 0 ? Reason.CHILDREN_ENDED : Reason.NO_KNOWN_ACTIVITY; }

    /** 外部服务的登记状态：拒绝后不会自行推进，结果未知须先查询原操作。 */
    public static Reason service(String status) {
        return switch (status) {
            case "REJECTED", "CANCELLED" -> Reason.SERVICE_REJECTED;
            case "UNKNOWN" -> Reason.SERVICE_UNKNOWN;
            default -> Reason.SERVICE_TASK;
        };
    }
}
