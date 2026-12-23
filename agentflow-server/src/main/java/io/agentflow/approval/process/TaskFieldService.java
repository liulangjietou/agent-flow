package io.agentflow.approval.process;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import io.agentflow.approval.ApplicationFieldViews;
import io.agentflow.approval.SubprocessExecutionLocks;
import io.agentflow.approval.model.Application;
import io.agentflow.approval.model.ApplicationStatus;
import io.agentflow.approval.model.SubmissionRound;
import io.agentflow.approval.model.TaskAction;
import io.agentflow.approval.model.TaskDelegation;
import io.agentflow.approval.process.mapper.TaskFieldChangeMapper;
import io.agentflow.approval.repository.ApplicationRepository;
import io.agentflow.approval.repository.SubmissionRoundRepository;
import io.agentflow.approval.service.ProcessRuntimePort;
import io.agentflow.approval.service.TaskAuditPort;
import io.agentflow.approval.service.TaskRecipientDirectory;
import io.agentflow.common.Actor;
import io.agentflow.common.CurrentActor;
import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import io.agentflow.common.JsonUtil;
import io.agentflow.common.SystemRole;
import io.agentflow.definition.DefinitionDraftRepository;
import io.agentflow.form.FormSchema;
import io.agentflow.mybatis.SqlRow;
import io.agentflow.mybatis.SqlRows;
import io.agentflow.organization.OrganizationChoices;
import io.agentflow.servicetask.ServiceTaskBindings;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.flowable.engine.TaskService;
import org.flowable.task.api.DelegationState;
import org.flowable.task.api.Task;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 审批人在办理时填写本节点可编辑的字段，并保留每次修改前后的内容。
 * 字段规则属于表单和申请聚合；引擎条件数据、审计与留痕跨越多个聚合，由本服务在同一事务内编排。
 * @author owlzhangfq@gmail.com
 */
@Service
public class TaskFieldService {
    static final String FILL_ACTION = "FILL_FIELDS";
    private static final String FILL_SUMMARY = "修改了申请内容";
    private final CurrentActor actors;
    private final FlowableTaskAuthorization authorization;
    private final FlowableApprovalResponsibilities responsibilities;
    private final SubprocessExecutionLocks executionLocks;
    private final ApplicationRepository applications;
    private final SubmissionRoundRepository rounds;
    private final ProcessRuntimePort runtime;
    private final TaskService tasks;
    private final TaskRecipientDirectory recipients;
    private final OrganizationChoices organizationChoices;
    private final DefinitionDraftRepository definitions;
    private final ServiceTaskBindings serviceTasks;
    private final TaskAuditPort audit;
    private final TaskFieldChangeMapper changes;
    private final ApplicationFieldViews views;
    private final JsonUtil json;

    /** 注入审批事务内的权威来源。 */
    public TaskFieldService(CurrentActor actors, FlowableTaskAuthorization authorization,
            FlowableApprovalResponsibilities responsibilities, SubprocessExecutionLocks executionLocks,
            ApplicationRepository applications, SubmissionRoundRepository rounds, ProcessRuntimePort runtime, TaskService tasks,
            TaskRecipientDirectory recipients, OrganizationChoices organizationChoices, DefinitionDraftRepository definitions,
            ServiceTaskBindings serviceTasks, TaskAuditPort audit, TaskFieldChangeMapper changes, ApplicationFieldViews views, JsonUtil json) {
        this.actors = actors; this.authorization = authorization; this.responsibilities = responsibilities;
        this.executionLocks = executionLocks; this.applications = applications;
        this.rounds = rounds; this.runtime = runtime; this.tasks = tasks; this.recipients = recipients;
        this.organizationChoices = organizationChoices; this.definitions = definitions; this.serviceTasks = serviceTasks;
        this.audit = audit; this.changes = changes; this.views = views; this.json = json;
    }

    /** 幂等回放同样核对当前审批资格。 */
    public void requireActor() {
        Actor actor = actors.actor();
        actor.requireRole(SystemRole.APPROVER);
        if (!recipients.eligible(actor.tenantId(), actor.userId())) throw new DomainException(ErrorCode.FORBIDDEN, "Current organization approval eligibility is missing");
    }

    /** 没有可填写字段时表单为空；代理人和受托协办人不能修改申请内容。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Editable editable(String taskId) {
        Actor actor = actors.actor();
        Task task = authorization.require(taskId, actor);
        Application application = authorization.application(actor, task);
        if (supported(application, task)) return editable(application, task, application.payload());
        int version = application.formSchema() == null ? FormSchema.CURRENT_VERSION : application.formSchema().schemaVersion();
        return new Editable(taskId, application.version(), new FormSchema(version, List.of()), Map.of(), false);
    }

    /** 按拟修改的内容返回适用字段，不保存；显示条件只在服务端求值，不向办理人说明条件或其他字段的内容。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Editable preview(String taskId, FillInput input) {
        Actor actor = actors.actor();
        Task task = authorization.require(taskId, actor);
        Application application = authorization.application(actor, task);
        application.checkVersion(input.expectedVersion());
        if (!supported(application, task)) throw notEditable();
        return editable(application, task, application.formSchema().proposeAtNode(task.getTaskDefinitionKey(), application.payload(), input.values()));
    }

    private static Editable editable(Application application, Task task, Map<String, Object> payload) {
        var schema = application.formSchema(); String node = task.getTaskDefinitionKey();
        var fields = schema.editableFields(node, payload);
        var values = new LinkedHashMap<String, Object>();
        fields.stream().map(FormSchema.Field::key).filter(payload::containsKey).forEach(key -> values.put(key, payload.get(key)));
        return new Editable(task.getId(), application.version(), new FormSchema(schema.schemaVersion(), fields.stream().map(FormSchema.Field::standalone).toList()),
                values, schema.grantedFields(node).stream().anyMatch(field -> field.visibleWhen() != null));
    }

    private static DomainException notEditable() {
        return new DomainException(ErrorCode.TASK_FIELD_NOT_EDITABLE, "The current task does not allow filling fields");
    }

    /** 修改立即生效并参与后续条件判断；任务仍待办理，提交轮次保留申请人提交的原文。 */
    @Transactional
    public Receipt fill(String taskId, FillInput input) {
        Actor actor = actors.actor();
        Application application = executionLocks.lock(authorization.application(actor, authorization.require(taskId, actor)));
        // 等待锁期间任务可能已被他人办理，必须重新授权。
        Task task = authorization.require(taskId, actor);
        application.checkVersion(input.expectedVersion());
        if (!supported(application, task)) throw notEditable();
        var before = application.payload();
        application.fillTaskFields(input.expectedVersion(), task.getTaskDefinitionKey(), input.values());
        var after = application.payload();
        var changed = new LinkedHashSet<String>();
        application.formSchema().fields().stream().map(FormSchema.Field::key)
                .filter(key -> !Objects.equals(before.get(key), after.get(key))).forEach(changed::add);
        if (changed.isEmpty()) throw new DomainException(ErrorCode.TASK_FIELD_CHANGE_CONFLICT, "The submitted values do not change the application");
        organizationChoices.requireActive(application.tenantId(), application.formSchema(), only(after, changed));
        // 后续服务任务的参数在提交时核对过，修改后重新核对，避免流程走到该节点才失败。
        definitions.findPublished(application.tenantId(), application.processKey(), application.definitionVersion())
                .ifPresent(published -> serviceTasks.requireReady(application.tenantId(), published.graph(), application.formSchema(), after));
        runtime.updateBusinessPayload(new ProcessRuntimePort.UpdateBusinessPayload(application.tenantId(), application.id(),
                application.roundNo(), task.getProcessInstanceId(), after));
        applications.update(application, input.expectedVersion());
        changes.append(UUID.randomUUID().toString(), application.tenantId(), application.id().toString(), application.roundNo(), application.version(),
                taskId, task.getTaskDefinitionKey(), task.getName(), actor.userId(), json.write(only(before, changed)), json.write(only(after, changed)),
                Instant.now().truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC));
        // 审计对更多人可见；连数量也不记录，否则能与可见字段对比，推测出隐藏字段。
        String eventId = audit.record(new TaskAuditPort.TaskOperation(application.tenantId(), application.businessNo(), taskId, application.id(),
                application.version(), application.roundNo(), task.getProcessInstanceId(), actor.userId(), FILL_ACTION,
                FILL_SUMMARY, null, task.getTaskDefinitionKey(), task.getName(),
                ApplicationStatus.IN_APPROVAL, ApplicationStatus.IN_APPROVAL));
        return new Receipt(taskId, application.id(), application.version(), eventId);
    }

    /** 调用方已完成申请读取授权；内容按查看人在对应轮次的字段权限展示，完全隐藏的修改不返回。 */
    public List<Change> history(Application application) {
        var fields = new HashMap<Integer, ApplicationFieldViews.RoundFields>();
        return SqlRows.map(changes.findAll(application.tenantId(), application.id().toString()),
                row -> change(row, fields.computeIfAbsent(row.getInt("round_no"), round -> views.roundFields(application, round)))).stream()
                .filter(change -> !change.formSchema().fields().isEmpty()).toList();
    }

    /** 审计时间线统一使用不含数量的说明，旧版本保存的字段数量不再展示。 */
    public static String auditComment(String action, String comment) { return FILL_ACTION.equals(action) ? FILL_SUMMARY : comment; }

    private Change change(SqlRow row, ApplicationFieldViews.RoundFields fields) {
        String node = row.getString("node_id");
        var before = json.map(row.getString("before_json")); var after = json.map(row.getString("after_json"));
        var keys = new LinkedHashSet<>(before.keySet()); keys.addAll(after.keySet());
        var shownBefore = fields.changed(keys, before); var shownAfter = fields.changed(keys, after);
        // 未授权给本节点却发生变化的字段，只能是保存时自动计算的结果。
        var granted = fields.schema().grantedFields(node).stream().map(FormSchema.Field::key).collect(Collectors.toSet());
        var linked = shownAfter.schema().fields().stream().map(FormSchema.Field::key).filter(key -> !granted.contains(key)).toList();
        return new Change(UUID.fromString(row.getString("id")), row.getInt("round_no"), node, row.getString("node_name"), row.getString("actor_id"),
                row.getObject("changed_at", OffsetDateTime.class).toInstant(), shownAfter.schema(), linked, shownBefore.payload(), shownAfter.payload());
    }

    private boolean supported(Application application, Task task) {
        if (application.businessReference() != null || application.formSchema() == null || application.status() != ApplicationStatus.IN_APPROVAL
                || !new TaskDelegation(task.getOwner(), task.getDelegationState() == DelegationState.PENDING)
                    .allowedActions(task.getAssignee() != null).contains(TaskAction.APPROVE)) return false;
        // 会签中已有人表示意见后，内容不能再变，否则先前意见对应的不是最终内容。
        if (tasks.getVariable(task.getId(), FlowableCountersignMembers.COMPLETED) instanceof Number completed && completed.intValue() > 0) return false;
        // 后加签时原审批人已经同意当前内容；标记只在本任务上，退回后重新生成的任务恢复填写。
        if (!responsibilities.priorApprovers(task).isEmpty()) return false;
        return rounds.findByRound(application.tenantId(), application.id(), application.roundNo())
                .filter(round -> round.status() == SubmissionRound.Status.IN_APPROVAL && round.processInstanceId().equals(task.getProcessInstanceId())).isPresent();
    }

    /** 缺失的键保存为 null，修改记录能区分清空与未涉及。 */
    private static Map<String, Object> only(Map<String, Object> payload, Set<String> keys) {
        var result = new LinkedHashMap<String, Object>();
        keys.forEach(key -> result.put(key, payload.get(key)));
        return result;
    }

    /**
     * 当前任务可填写的字段及现有内容；conditional 表示部分授权字段是否适用取决于内容，修改后需要重新预览。
     * @author owlzhangfq@gmail.com
     */
    public record Editable(String taskId, long applicationVersion, FormSchema formSchema, Map<String, Object> values, boolean conditional) { }

    /**
     * values 只包含要修改的字段，null 表示清空。
     * @author owlzhangfq@gmail.com
     */
    public record FillInput(@NotNull @Positive Long expectedVersion, @NotEmpty Map<String, Object> values) {
        /** 拒绝未定义字段。 */
        @JsonAnySetter public void rejectUnknown(String name, Object value) { throw new IllegalArgumentException("Unknown task field input"); }
    }

    /** @author owlzhangfq@gmail.com */
    public record Receipt(String taskId, UUID applicationId, long applicationVersion, String auditEventId) { }

    /**
     * 一次修改前后的内容，formSchema 只含查看人可见的已修改字段；linkedFields 是其中随填写自动计算的字段。
     * @author owlzhangfq@gmail.com
     */
    public record Change(UUID id, int roundNo, String nodeId, String nodeName, String actor, Instant changedAt, FormSchema formSchema,
                         List<String> linkedFields, Map<String, Object> before, Map<String, Object> after) { }
}
