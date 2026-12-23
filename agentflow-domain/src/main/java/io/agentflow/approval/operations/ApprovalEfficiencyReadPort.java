package io.agentflow.approval.operations;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * 审批耗时与积压的租户级只读统计。耗时按节点实际起止计算，会签不累加成员；没有样本时分位数为空。
 * @author owlzhangfq@gmail.com
 */
public interface ApprovalEfficiencyReadPort {
    /** 历史耗时按提交日期取轮次；当前积压不受日期影响，两者来自同一快照。 */
    Report read(String tenantId, ApprovalOperationsReadPort.Query query, Instant generatedAt);

    /** 某个节点当前等待的申请，等待最久的在前。 */
    WaitingPage waiting(String tenantId, WaitingQuery query, Instant generatedAt);

    /**
     * 整轮耗时：只有已批准且时刻有效的轮次是样本，其余结果分别计数，合计等于 rounds。
     * @author owlzhangfq@gmail.com
     */
    record RoundSpan(long rounds, long samples, Long p50Seconds, Long p90Seconds, long returned, long rejected,
                     long terminated, long inApproval, long invalidTiming) { }

    /**
     * 按流程版本统计的整轮耗时。
     * @author owlzhangfq@gmail.com
     */
    record VersionSpan(String processKey, long definitionVersion, RoundSpan span) { }

    /**
     * 按提交时冻结的法人与部门名称统计；两项为空表示提交时没有记录组织。
     * @author owlzhangfq@gmail.com
     */
    record OrganizationSpan(String legalEntityName, String departmentName, RoundSpan span) { }

    /**
     * 按第几轮提交统计；andAbove 表示包含之后的全部轮次。
     * @author owlzhangfq@gmail.com
     */
    record RoundNumberSpan(int roundNo, boolean andAbove, RoundSpan span) { }

    /**
     * 节点办理一次指从激活到得出结论。repeatVisits 是同一申请再次办理该节点的次数。
     * 样本、未完成、终止、无办理记录和时刻异常合计等于 visits。
     * @author owlzhangfq@gmail.com
     */
    record NodeSpan(String processKey, long definitionVersion, String nodeId, String nodeName, long visits, long applications,
                    long repeatVisits, long samples, Long p50Seconds, Long p90Seconds, long unfinished, long terminated,
                    long unrecorded, long invalidTiming) { }

    /**
     * 当前等待节点结论的申请数与待办数；会签一次只算一份申请。
     * @author owlzhangfq@gmail.com
     */
    record WaitingNode(String processKey, long definitionVersion, String nodeId, String nodeName, long approvals, long tasks,
                       long p50Seconds, long p90Seconds, Instant oldestStartedAt, long oldestSeconds) { }

    /**
     * 积压合计不受展示上限影响；暂停的申请不计入等待，单独计数。
     * @author owlzhangfq@gmail.com
     */
    record Backlog(long approvals, long tasks, long pausedApprovals, List<WaitingNode> nodes, boolean moreNodes) { }

    /**
     * unverifiedRounds 无法对应流程历史，不计入节点统计；unrecordedHistoricalRounds 没有提交快照，不计入任何耗时。
     * @author owlzhangfq@gmail.com
     */
    record Report(Instant generatedAt, LocalDate from, LocalDate to, String timeZone, String processKey, Long definitionVersion,
                  String organization, RoundSpan total, List<VersionSpan> versions, boolean moreVersions,
                  List<OrganizationSpan> organizations, boolean moreOrganizations, List<RoundNumberSpan> roundNumbers,
                  List<NodeSpan> nodes, boolean moreNodes, long unverifiedRounds, long unrecordedHistoricalRounds, Backlog backlog) { }

    /**
     * 节点等待明细的筛选与续页位置。
     * @author owlzhangfq@gmail.com
     */
    record WaitingQuery(String processKey, long definitionVersion, String nodeId, String organization, Instant afterStartedAt, String afterId) { }

    /**
     * 不含审批正文与处理人，管理员从申请编号进入原详情。
     * @author owlzhangfq@gmail.com
     */
    record WaitingApproval(String applicationId, String businessNo, String title, int roundNo, Instant startedAt, long waitingSeconds, long openTasks) { }

    /**
     * 续页使用最后一项的开始时间和申请编号。
     * @author owlzhangfq@gmail.com
     */
    record WaitingPage(Instant generatedAt, List<WaitingApproval> items, boolean more) { }
}
