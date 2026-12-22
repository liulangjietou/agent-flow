package io.agentflow.approval.process;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import io.agentflow.approval.SubprocessExecutionLocks;
import io.agentflow.approval.model.Application;
import io.agentflow.approval.model.ApplicationStatus;
import io.agentflow.approval.model.SubmissionRound;
import io.agentflow.approval.model.TaskAction;
import io.agentflow.approval.model.TaskDelegation;
import io.agentflow.approval.repository.ApplicationRepository;
import io.agentflow.approval.repository.SubmissionRoundRepository;
import io.agentflow.approval.service.TaskAuditPort;
import io.agentflow.approval.service.TaskRecipientDirectory;
import io.agentflow.common.Actor;
import io.agentflow.common.CurrentActor;
import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import io.agentflow.common.SystemRole;
import io.agentflow.notification.ApprovalNotificationService;
import io.agentflow.notification.TaskAudiencePort;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.flowable.bpmn.model.ExclusiveGateway;
import org.flowable.bpmn.model.FlowNode;
import org.flowable.bpmn.model.SequenceFlow;
import org.flowable.bpmn.model.ServiceTask;
import org.flowable.bpmn.model.UserTask;
import org.flowable.engine.HistoryService;
import org.flowable.engine.RepositoryService;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.flowable.task.api.DelegationState;
import org.flowable.task.api.Task;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 审批人在本轮内改变后续路径：退回到已办理的前序节点，或同意后再追加一名审批人。
 * 业务单据（费用、采购、预算等）的审批链由单据固定，不开放这两项操作。
 * @author owlzhangfq@gmail.com
 */
@Service
public class TaskRoutingService {
    static final String RETURN_ACTION = "RETURN_TO_NODE";
    static final String APPEND_ACTION = "APPEND_APPROVER";
    private static final String COPY_IMPLEMENTATION = "${flowableCopyRecipients.deliver(";
    private final CurrentActor actors;
    private final FlowableTaskAuthorization authorization;
    private final FlowableApprovalResponsibilities responsibilities;
    private final FlowableNodeReturns returns;
    private final ApplicationRepository applications;
    private final SubmissionRoundRepository rounds;
    private final SubprocessExecutionLocks executionLocks;
    private final TaskService tasks;
    private final RuntimeService runtime;
    private final HistoryService history;
    private final RepositoryService repository;
    private final TaskRecipientDirectory recipients;
    private final TaskAuditPort audit;
    private final ApprovalNotificationService notifications;

    /** 引擎位置、申请版本、审计和通知跨越多个聚合，由应用服务在同一事务内编排。 */
    public TaskRoutingService(CurrentActor actors, FlowableTaskAuthorization authorization, FlowableApprovalResponsibilities responsibilities,
            FlowableNodeReturns returns, ApplicationRepository applications, SubmissionRoundRepository rounds,
            SubprocessExecutionLocks executionLocks, TaskService tasks, RuntimeService runtime, HistoryService history,
            RepositoryService repository, TaskRecipientDirectory recipients, TaskAuditPort audit, ApprovalNotificationService notifications) {
        this.actors = actors; this.authorization = authorization; this.responsibilities = responsibilities; this.returns = returns;
        this.applications = applications; this.rounds = rounds; this.executionLocks = executionLocks; this.tasks = tasks;
        this.runtime = runtime; this.history = history; this.repository = repository; this.recipients = recipients;
        this.audit = audit; this.notifications = notifications;
    }

    /** 幂等回放同样核对当前审批资格。 */
    public void requireActor() {
        Actor actor = actors.actor();
        actor.requireRole(SystemRole.APPROVER);
        if (!recipients.eligible(actor.tenantId(), actor.userId())) throw new DomainException(ErrorCode.FORBIDDEN, "Current organization approval eligibility is missing");
    }

    /** 两个列表都可能为空，表示当前任务不支持对应操作；代理人不能改变审批路径。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Options options(String taskId) {
        Actor actor = actors.actor();
        Task task = authorization.require(taskId, actor);
        Application application = authorization.application(actor, task);
        if (!supported(application, task)) return new Options(taskId, application.version(), List.of(), List.of());
        var appendable = countersign(task) ? List.<String>of()
                : authorization.allowedTargets(task, recipients.approvers(actor.tenantId())).stream()
                    .filter(user -> !user.equals(actor.userId())).distinct().sorted().toList();
        return new Options(taskId, application.version(), returnTargets(task), appendable);
    }

    /** 本轮不结束、表单不解锁；目标节点按原规则重新选人，其后的节点需要重新办理。 */
    @Transactional
    public Receipt returnTo(String taskId, ReturnInput input) {
        var context = lock(taskId, input.expectedVersion());
        Task task = context.task(); Application application = context.application(); Actor actor = context.actor();
        var target = returnTargets(task).stream().filter(node -> node.nodeId().equals(input.targetNodeId())).findFirst()
                .orElseThrow(() -> new DomainException(ErrorCode.TASK_RETURN_TARGET_UNAVAILABLE, "The selected node cannot be returned to from the current task"));
        List<TaskAudiencePort.Audience> closing = notifications.beforeCountersignCompletion(application, tasks.createTaskQuery()
                .processInstanceId(task.getProcessInstanceId()).active().list().stream().map(Task::getId)
                .filter(id -> !id.equals(taskId)).collect(Collectors.toSet()));
        var previousTasks = notifications.pendingTaskIds(application);
        if (task.getAssignee() == null) tasks.claim(taskId, actor.userId());
        tasks.addComment(taskId, task.getProcessInstanceId(), input.comment());
        returns.record(task.getProcessInstanceId(), target.nodeId(), Instant.now().truncatedTo(ChronoUnit.MILLIS));
        // 重新办理的节点不再沿用旧批准人，否则职责分离会误排除本次应办理的人员。
        reachable(flowNodes(task), target.nodeId()).forEach(node -> responsibilities.clearApprovals(task.getProcessInstanceId(), node));
        runtime.createChangeActivityStateBuilder().processInstanceId(task.getProcessInstanceId())
                .moveActivityIdTo(task.getTaskDefinitionKey(), target.nodeId()).changeState();
        requireReopened(application, task.getProcessInstanceId(), target.nodeId());
        applications.update(application, input.expectedVersion());
        String eventId = record(context, RETURN_ACTION, "退回至「" + target.nodeName() + "」：" + input.comment().strip(), null);
        notifications.processAdvanced(application, actor.userId(), taskId, task.getName(), previousTasks);
        notifications.countersignCompleted(application, actor.userId(), closing);
        return new Receipt(taskId, application.id(), application.version(), RETURN_ACTION, target.nodeId(), null, eventId);
    }

    /** 当前审批人先表示同意，节点仍未完成；被追加的人同意后流程才继续，也可以驳回或退回。 */
    @Transactional
    public Receipt append(String taskId, AppendInput input) {
        var context = lock(taskId, input.expectedVersion());
        Task task = context.task(); Application application = context.application(); Actor actor = context.actor();
        if (countersign(task)) throw new DomainException(ErrorCode.COUNTERSIGN_ASSIGNMENT_FIXED, "Use countersign membership changes for countersign tasks");
        if (input.targetUser().equals(actor.userId()) || !recipients.approvers(actor.tenantId()).contains(input.targetUser())) {
            throw new DomainException(ErrorCode.INVALID_TASK_RECIPIENT, "The recipient must be another active approver in this tenant");
        }
        authorization.requireTargetAllowed(task, input.targetUser());
        responsibilities.recordPriorApproval(task, actor.userId());
        if (input.comment() != null && !input.comment().isBlank()) tasks.addComment(taskId, task.getProcessInstanceId(), input.comment());
        // 重新读取以带上刚写入的身份链接；原委派关系已经结束。
        Task current = tasks.createTaskQuery().taskId(taskId).singleResult();
        current.setOwner(null);
        current.setDelegationState(null);
        current.setAssignee(input.targetUser());
        tasks.saveTask(current);
        applications.update(application, input.expectedVersion());
        String eventId = record(context, APPEND_ACTION, input.comment(), input.targetUser());
        notifications.countersignAdded(application, actor.userId(), taskId);
        return new Receipt(taskId, application.id(), application.version(), APPEND_ACTION, null, input.targetUser(), eventId);
    }

    private Context lock(String taskId, long expectedVersion) {
        Actor actor = actors.actor();
        Application application = executionLocks.lock(authorization.application(actor, authorization.require(taskId, actor)));
        // 等待锁期间任务可能已被他人办理，必须重新授权。
        Task task = authorization.require(taskId, actor);
        if (!supported(application, task)) throw new DomainException(ErrorCode.TASK_ROUTING_UNSUPPORTED, "The approval path of this application is fixed");
        new TaskDelegation(task.getOwner(), task.getDelegationState() == DelegationState.PENDING).requireAction(TaskAction.APPROVE);
        application.recordTaskAction(expectedVersion);
        return new Context(actor, application, task);
    }

    private boolean supported(Application application, Task task) {
        if (application.businessReference() != null || application.status() != ApplicationStatus.IN_APPROVAL) return false;
        return rounds.findByRound(application.tenantId(), application.id(), application.roundNo())
                .filter(round -> round.status() == SubmissionRound.Status.IN_APPROVAL && round.processInstanceId().equals(task.getProcessInstanceId())).isPresent();
    }

    private boolean countersign(Task task) { return tasks.getVariable(task.getId(), FlowableCountersignMembers.MEMBERS) != null; }

    /**
     * 只允许退回到本轮已经办理、且中间只经过人工审批、条件分支和抄送的节点。
     * 并行网关会让汇聚永久缺少分支；等待、服务任务和子流程重复执行会产生重复的外部影响。
     */
    private List<ReturnTarget> returnTargets(Task task) {
        String instance = task.getProcessInstanceId(), currentNode = task.getTaskDefinitionKey();
        if (!Set.of(currentNode).equals(Set.copyOf(runtime.getActiveActivityIds(instance)))) return List.of();
        var nodes = flowNodes(task);
        var past = returns.read(instance);
        return history.createHistoricTaskInstanceQuery().processInstanceId(instance).finished()
                .orderByHistoricTaskInstanceEndTime().asc().list().stream()
                .filter(item -> item.getDeleteReason() == null && !item.getTaskDefinitionKey().equals(currentNode))
                // 已被之前的退回作废、尚未重新办理的节点不再是可退回节点。
                .filter(item -> past.stream().noneMatch(entry -> item.getCreateTime().before(Date.from(entry.at()))
                        && reachable(nodes, entry.nodeId()).contains(item.getTaskDefinitionKey())))
                .map(item -> item.getTaskDefinitionKey()).distinct()
                .filter(id -> nodes.get(id) instanceof UserTask && replayable(nodes, id, currentNode))
                .map(id -> new ReturnTarget(id, nodes.get(id).getName())).toList();
    }

    private static boolean replayable(Map<String, FlowNode> nodes, String target, String current) {
        var forward = reachable(nodes, target);
        return forward.contains(current) && forward.stream().filter(id -> !id.equals(target) && !id.equals(current))
                .filter(id -> reachable(nodes, id).contains(current)).map(nodes::get)
                .allMatch(node -> node instanceof UserTask || node instanceof ExclusiveGateway
                        || node instanceof ServiceTask service && service.getImplementation() != null
                            && service.getImplementation().startsWith(COPY_IMPLEMENTATION));
    }

    /** 结构取自实例实际绑定的发布版本，不按当前最新定义推断。 */
    private Map<String, FlowNode> flowNodes(Task task) {
        var result = new HashMap<String, FlowNode>();
        repository.getBpmnModel(task.getProcessDefinitionId()).getMainProcess().getFlowElements().stream()
                .filter(FlowNode.class::isInstance).map(FlowNode.class::cast).forEach(node -> result.put(node.getId(), node));
        return result;
    }

    private static Set<String> reachable(Map<String, FlowNode> nodes, String source) {
        var visited = new HashSet<String>();
        var pending = new ArrayDeque<>(List.of(source));
        while (!pending.isEmpty()) {
            String id = pending.removeFirst();
            if (nodes.containsKey(id) && visited.add(id)) nodes.get(id).getOutgoingFlows().stream().map(SequenceFlow::getTargetRef).forEach(pending::add);
        }
        return visited;
    }

    private void requireReopened(Application application, String instance, String nodeId) {
        var reopened = tasks.createTaskQuery().processInstanceId(instance).list();
        if (reopened.isEmpty() || reopened.stream().anyMatch(item -> !nodeId.equals(item.getTaskDefinitionKey()))) {
            throw new DomainException(ErrorCode.TASK_RETURN_TARGET_UNAVAILABLE, "The selected node did not create a pending task");
        }
        // 固定审批账号可能在首次办理后停用；不能退回成无人能办的待办。
        if (reopened.stream().anyMatch(item -> item.getAssignee() != null && !recipients.eligible(application.tenantId(), item.getAssignee()))) {
            throw new DomainException(ErrorCode.ORGANIZATION_NO_APPROVERS, "A fixed approver is no longer eligible");
        }
    }

    private String record(Context context, String action, String comment, String targetUser) {
        Application application = context.application(); Task task = context.task();
        return audit.record(new TaskAuditPort.TaskOperation(application.tenantId(), application.businessNo(), task.getId(), application.id(),
                application.version(), application.roundNo(), task.getProcessInstanceId(), context.actor().userId(), action, comment, targetUser,
                task.getTaskDefinitionKey(), task.getName(), ApplicationStatus.IN_APPROVAL, ApplicationStatus.IN_APPROVAL));
    }

    /**
     * 锁内重新核对过的操作人、申请和任务。
     * @author owlzhangfq@gmail.com
     */
    private record Context(Actor actor, Application application, Task task) { }

    /**
     * 当前任务可用的退回节点与可追加人员；读取结果不代替写入时的重新校验。
     * @author owlzhangfq@gmail.com
     */
    public record Options(String taskId, long applicationVersion, List<ReturnTarget> returnTargets, List<String> additionalApprovers) { }

    /**
     * 本轮已办理过的人工节点。
     * @author owlzhangfq@gmail.com
     */
    public record ReturnTarget(String nodeId, String nodeName) { }

    /**
     * 退回必须写明原因，供目标节点审批人了解要重新核对的内容。
     * @author owlzhangfq@gmail.com
     */
    public record ReturnInput(@NotBlank @Size(max = 128) String targetNodeId, @NotBlank @Size(max = 2000) String comment,
                              @NotNull @Positive Long expectedVersion) {
        /** 拒绝未定义字段，避免客户端误以为可以附带其他审批结论。 */
        @JsonAnySetter public void rejectUnknown(String name, Object value) { throw new IllegalArgumentException("Unknown return field"); }
    }

    /**
     * 追加审批人等同于当前审批人已同意，意见选填。
     * @author owlzhangfq@gmail.com
     */
    public record AppendInput(@NotBlank @Size(max = 128) String targetUser, @Size(max = 2000) String comment,
                              @NotNull @Positive Long expectedVersion) {
        /** 拒绝未定义字段。 */
        @JsonAnySetter public void rejectUnknown(String name, Object value) { throw new IllegalArgumentException("Unknown additional approver field"); }
    }

    /**
     * 回执只含本次操作的结果；targetNodeId 与 targetUser 按操作二选一。
     * @author owlzhangfq@gmail.com
     */
    public record Receipt(String taskId, UUID applicationId, long applicationVersion, String action, String targetNodeId,
                          String targetUser, String auditEventId) { }
}
