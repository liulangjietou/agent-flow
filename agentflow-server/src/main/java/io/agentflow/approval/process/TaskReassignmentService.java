package io.agentflow.approval.process;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import io.agentflow.approval.SubprocessExecutionLocks;
import io.agentflow.approval.model.Application;
import io.agentflow.approval.model.ApplicationStatus;
import io.agentflow.approval.model.SubmissionRound;
import io.agentflow.approval.repository.ApplicationRepository;
import io.agentflow.approval.repository.SubmissionRoundRepository;
import io.agentflow.approval.service.TaskAuditPort;
import io.agentflow.approval.service.TaskRecipientDirectory;
import io.agentflow.common.Actor;
import io.agentflow.common.CurrentActor;
import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import io.agentflow.common.SystemRole;
import io.agentflow.expense.ExpenseProjectApprovalPolicy;
import io.agentflow.notification.ApprovalNotificationService;
import io.agentflow.notification.TaskAudiencePort;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.flowable.engine.TaskService;
import org.flowable.task.api.Task;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 审批人离岗后由管理员改派在途责任；改派只更换责任人，不产生审批意见，也不放宽原节点的职责约束。
 * @author owlzhangfq@gmail.com
 */
@Service
public class TaskReassignmentService {
    private static final String ACTION = "REASSIGN";
    private final CurrentActor actors;
    private final ApplicationRepository applications;
    private final SubmissionRoundRepository rounds;
    private final SubprocessExecutionLocks executionLocks;
    private final TaskService tasks;
    private final TaskRecipientDirectory recipients;
    private final FlowableTaskAuthorization authorization;
    private final FlowableCountersignRuntime countersign;
    private final TaskAudiencePort audience;
    private final TaskAuditPort audit;
    private final ApprovalNotificationService notifications;

    /** 申请、引擎任务、审计和通知跨越多个聚合，由应用服务在同一事务内编排。 */
    public TaskReassignmentService(CurrentActor actors, ApplicationRepository applications, SubmissionRoundRepository rounds,
            SubprocessExecutionLocks executionLocks, TaskService tasks, TaskRecipientDirectory recipients,
            FlowableTaskAuthorization authorization, FlowableCountersignRuntime countersign, TaskAudiencePort audience,
            TaskAuditPort audit, ApprovalNotificationService notifications) {
        this.actors = actors; this.applications = applications; this.rounds = rounds; this.executionLocks = executionLocks;
        this.tasks = tasks; this.recipients = recipients; this.authorization = authorization; this.countersign = countersign;
        this.audience = audience; this.audit = audit; this.notifications = notifications;
    }

    /** 幂等回放同样核对当前管理员身份。 */
    public Actor requireAdministrator() {
        Actor actor = actors.actor();
        actor.requireRole(SystemRole.ADMIN);
        return actor;
    }

    /** 列出本轮未完成待办及当前仍能办理的人员；名单为空表示这张待办已无人可以处理。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Item> pending(UUID id, int roundNo) {
        Actor actor = requireAdministrator();
        var application = application(actor, id);
        var round = activeRound(application, roundNo);
        var effective = audience.unfinished(actor.tenantId(), id).stream()
                .collect(Collectors.toMap(TaskAudiencePort.Audience::taskId, TaskAudiencePort.Audience::recipients));
        return tasks.createTaskQuery().processInstanceId(round.processInstanceId()).includeProcessVariables().list().stream()
                .sorted(Comparator.comparing(Task::getCreateTime).thenComparing(Task::getId))
                .map(task -> new Item(task.getId(), task.getTaskDefinitionKey(), task.getName(), task.getAssignee(),
                        effective.getOrDefault(task.getId(), List.of()).stream().sorted().toList(), multiInstance(task),
                        !authorization.fixedProjectMembers(task), task.getCreateTime().toInstant(),
                        task.getDueDate() == null ? null : task.getDueDate().toInstant()))
                .toList();
    }

    /** 可选人员与执行改派使用同一套资格、职责和会签规则。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<String> targets(UUID id, int roundNo, String taskId) {
        Actor actor = requireAdministrator();
        Task task = task(activeRound(application(actor, id), roundNo), taskId);
        if (authorization.fixedProjectMembers(task)) return List.of();
        Set<String> occupied = multiInstance(task) ? countersign.responsibleUsers(task) : Set.of();
        return authorization.allowedTargets(task, recipients.approvers(actor.tenantId())).stream()
                .filter(user -> !user.equals(actor.userId()) && !user.equals(task.getAssignee()) && !occupied.contains(user))
                .distinct().sorted().toList();
    }

    /** 锁后重新读取任务并校验目标，任何一步失败都回滚引擎、审计和通知。 */
    @Transactional
    public Receipt reassign(UUID id, int roundNo, String taskId, Input input) {
        Actor actor = requireAdministrator();
        Application application = executionLocks.lock(application(actor, id));
        Task task = task(activeRound(application, roundNo), taskId);
        if (task.isSuspended()) throw new DomainException(ErrorCode.INSTANCE_PAUSED, "Resume the approval instance before reassigning its tasks");
        if (authorization.fixedProjectMembers(task)) {
            throw new DomainException(ExpenseProjectApprovalPolicy.MEMBERS_FIXED, "Project approval membership is fixed by the original submission evidence");
        }
        requireTarget(actor, task, input.targetUser());
        String previous = task.getAssignee();
        application.recordTaskAction(input.expectedVersion());
        if (multiInstance(task)) countersign.replaceResponsibility(task, input.targetUser());
        // 原委派随责任一起结束，避免回交后又落到已经离岗的原责任人。
        task.setOwner(null);
        task.setDelegationState(null);
        task.setAssignee(input.targetUser());
        tasks.saveTask(task);
        applications.update(application, input.expectedVersion());
        String eventId = audit.record(new TaskAuditPort.TaskOperation(actor.tenantId(), application.businessNo(), taskId, id, application.version(),
                roundNo, task.getProcessInstanceId(), actor.userId(), ACTION, input.reason().strip(), input.targetUser(),
                task.getTaskDefinitionKey(), task.getName(), ApplicationStatus.IN_APPROVAL, ApplicationStatus.IN_APPROVAL));
        notifications.reassigned(application, actor.userId(), taskId);
        return new Receipt(taskId, id, roundNo, application.version(), previous, input.targetUser(), eventId);
    }

    private Application application(Actor actor, UUID id) {
        return applications.findById(actor.tenantId(), id).orElseThrow(TaskReassignmentService::unavailable);
    }

    private SubmissionRound activeRound(Application application, int roundNo) {
        var round = rounds.findByRound(application.tenantId(), application.id(), roundNo).orElseThrow(TaskReassignmentService::unavailable);
        if (application.status() != ApplicationStatus.IN_APPROVAL || application.roundNo() != roundNo
                || round.status() != SubmissionRound.Status.IN_APPROVAL) throw unavailable();
        return round;
    }

    /** 任务必须属于本轮原实例，不能借申请编号操作其他申请的任务。 */
    private Task task(SubmissionRound round, String taskId) {
        Task task = tasks.createTaskQuery().taskId(taskId).processInstanceId(round.processInstanceId()).includeProcessVariables().singleResult();
        if (task == null) throw unavailable();
        return task;
    }

    private void requireTarget(Actor actor, Task task, String target) {
        // 管理员不能把待办改派给自己，避免一人同时决定责任归属和审批结论。
        if (target.equals(actor.userId()) || target.equals(task.getAssignee()) || !recipients.approvers(actor.tenantId()).contains(target)) {
            throw new DomainException(ErrorCode.INVALID_TASK_RECIPIENT, "The recipient must be another active approver in this tenant");
        }
        authorization.requireTargetAllowed(task, target);
    }

    private boolean multiInstance(Task task) {
        return tasks.getVariable(task.getId(), FlowableCountersignMembers.MEMBERS) != null;
    }

    private static DomainException unavailable() {
        return new DomainException(ErrorCode.NOT_FOUND, "The pending task is not available in the current approval round");
    }

    /**
     * 未完成待办只投影责任信息，不携带表单内容；reassignable 为 false 表示名单由提交时依据固定。
     * @author owlzhangfq@gmail.com
     */
    public record Item(String taskId, String nodeId, String nodeName, String assignee, List<String> effectiveApprovers,
                       boolean countersign, boolean reassignable, Instant createdAt, Instant dueAt) { }

    /**
     * 明确目标、原因和申请版本；任务与轮次由路径绑定。
     * @author owlzhangfq@gmail.com
     */
    public record Input(@NotBlank @Size(max = 128) String targetUser, @NotBlank @Size(max = 2000) String reason,
                        @NotNull @Positive Long expectedVersion) {
        /** 禁止客户端附带节点跳转、期限或审批结论。 */
        @JsonAnySetter public void rejectUnknown(String name, Object value) { throw new IllegalArgumentException("Unknown reassignment field"); }
    }

    /**
     * 回执保留改派前后的责任人；原待办由候选人共享时没有 previousAssignee。
     * @author owlzhangfq@gmail.com
     */
    public record Receipt(String taskId, UUID applicationId, int roundNo, long applicationVersion, String previousAssignee,
                          String assignee, String auditEventId) { }
}
