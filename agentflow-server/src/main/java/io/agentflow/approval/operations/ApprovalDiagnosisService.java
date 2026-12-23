package io.agentflow.approval.operations;

import io.agentflow.approval.model.ApplicationStatus;
import io.agentflow.approval.model.SubmissionRound;
import io.agentflow.approval.operations.ApprovalDiagnosis.Action;
import io.agentflow.approval.operations.ApprovalDiagnosis.Reason;
import io.agentflow.approval.operations.mapper.ApprovalDiagnosisMapper;
import io.agentflow.approval.process.FlowableApprovalResponsibilities;
import io.agentflow.approval.service.TaskRecipientDirectory;
import io.agentflow.common.Actor;
import io.agentflow.common.CurrentActor;
import io.agentflow.common.DomainException;
import io.agentflow.common.SystemRole;
import io.agentflow.definition.DefinitionDraftRepository;
import io.agentflow.definition.DefinitionModels;
import io.agentflow.mybatis.SqlRow;
import io.agentflow.observability.DiagnosticContext;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.flowable.engine.runtime.ProcessInstance;
import org.flowable.identitylink.api.IdentityLinkType;
import org.flowable.task.api.Task;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 管理员跨申请查找需要处理的审批。事实分散在申请、引擎、组织与外部操作中，由应用服务批量读取后交给领域规则归类。
 * 全程只读；处置仍走改派、催办和实例控制的原用例。
 * @author owlzhangfq@gmail.com
 */
@Service
public class ApprovalDiagnosisService {
    private static final Logger LOG = LoggerFactory.getLogger(ApprovalDiagnosisService.class);
    /** 单批申请数，也是 IN 条件的上限。 */
    private static final int BATCH_SIZE = 100;
    /** 一次请求最多检查的申请数；没有查满也返回游标，由调用方决定是否继续。 */
    private static final int MAX_SCANNED = 500;
    private static final int MAX_LISTED_USERS = 10;
    private static final String SNAPSHOT_PATTERN = FlowableApprovalResponsibilities.SNAPSHOT_PREFIX.replace("_", "!_") + "%";

    private final CurrentActor actors;
    private final ApprovalDiagnosisMapper sqlMapper;
    private final RuntimeService runtime;
    private final TaskService tasks;
    private final TaskRecipientDirectory directory;
    private final FlowableApprovalResponsibilities responsibilities;
    private final DefinitionDraftRepository definitions;
    private final Duration urgeInterval;

    /** 催办间隔与催办用例读取同一项部署配置。 */
    public ApprovalDiagnosisService(CurrentActor actors, ApprovalDiagnosisMapper sqlMapper, RuntimeService runtime, TaskService tasks, TaskRecipientDirectory directory,
            FlowableApprovalResponsibilities responsibilities, DefinitionDraftRepository definitions, @Value("${agentflow.urge.interval:PT1H}") Duration urgeInterval) {
        this.actors = actors; this.sqlMapper = sqlMapper; this.runtime = runtime; this.tasks = tasks; this.directory = directory;
        this.responsibilities = responsibilities; this.definitions = definitions; this.urgeInterval = urgeInterval;
    }

    /** 同一申请的项目不会拆到两页，因此翻页期间处理了前面的申请也不会重复或漏项。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page find(ApprovalDiagnosisParameters query) {
        Actor actor = actors.actor();
        actor.requireRole(SystemRole.ADMIN);
        Instant now = Instant.now();
        var directoryView = new DirectoryView(actor.tenantId());
        var graphs = new HashMap<String, Optional<DefinitionModels.Graph>>();
        var items = new ArrayList<Item>();
        Instant afterTime = query.afterTime(); UUID afterId = query.afterId();
        int scanned = 0;
        while (scanned < MAX_SCANNED) {
            var rows = sqlMapper.applications(actor.tenantId(), query.processKey(), query.definitionVersion(), text(query.applicationId()), timestamp(query.from()),
                    timestamp(query.to()), timestamp(afterTime), text(afterId), BATCH_SIZE).stream().map(Subject::of).toList();
            if (rows.isEmpty()) return new Page(now, items, scanned, null);
            var batch = new Batch(actor, now, rows, directoryView, graphs);
            for (int index = 0; index < rows.size(); index++) {
                var subject = rows.get(index);
                items.addAll(batch.diagnose(subject, query));
                scanned++; afterTime = subject.createdAt(); afterId = subject.id();
                boolean last = index == rows.size() - 1 && rows.size() < BATCH_SIZE;
                if (last) return new Page(now, items, scanned, null);
                if (items.size() >= query.limit()) return new Page(now, items, scanned, ApprovalDiagnosisParameters.cursor(afterTime, afterId));
            }
        }
        return new Page(now, items, scanned, ApprovalDiagnosisParameters.cursor(afterTime, afterId));
    }

    private static String text(UUID value) { return value == null ? null : value.toString(); }
    private static Timestamp timestamp(Instant value) { return value == null ? null : Timestamp.from(value); }

    /**
     * 单批申请的事实快照，所有集合都在构造时一次读齐。
     * @author owlzhangfq@gmail.com
     */
    private final class Batch {
        private final Actor actor;
        private final Instant now;
        private final DirectoryView people;
        private final Map<String, Optional<DefinitionModels.Graph>> graphs;
        private final Map<String, ProcessInstance> instances;
        private final Map<String, List<Task>> pending;
        private final Map<String, List<SqlRow>> timers;
        private final Map<String, List<SqlRow>> events;
        private final Map<String, List<SqlRow>> services;
        private final Map<String, List<SqlRow>> children;
        private final Set<String> constrained;
        private final Map<String, Instant> urges;

        private Batch(Actor actor, Instant now, List<Subject> rows, DirectoryView people, Map<String, Optional<DefinitionModels.Graph>> graphs) {
            this.actor = actor; this.now = now; this.people = people; this.graphs = graphs;
            Set<String> ids = rows.stream().map(Subject::instanceId).filter(java.util.Objects::nonNull).collect(Collectors.toCollection(LinkedHashSet::new));
            boolean none = ids.isEmpty();
            instances = none ? Map.of() : runtime.createProcessInstanceQuery().processInstanceIds(ids).includeProcessVariables().list().stream()
                    .collect(Collectors.toMap(ProcessInstance::getId, value -> value));
            pending = none ? Map.of() : tasks.createTaskQuery().processInstanceIdIn(ids).includeProcessVariables().includeIdentityLinks().list().stream()
                    .sorted(Comparator.comparing(Task::getCreateTime).thenComparing(Task::getId)).collect(Collectors.groupingBy(Task::getProcessInstanceId));
            timers = none ? Map.of() : group(sqlMapper.timers(ids));
            events = none ? Map.of() : group(sqlMapper.events(ids));
            services = none ? Map.of() : group(sqlMapper.services(actor.tenantId(), ids));
            children = none ? Map.of() : group(sqlMapper.children(actor.tenantId(), ids));
            constrained = none ? Set.of() : new HashSet<>(sqlMapper.constrainedInstances(ids, SNAPSHOT_PATTERN, FlowableApprovalResponsibilities.CONSTRAINT_VARIABLES));
            var own = rows.stream().filter(row -> row.applicant().equals(actor.userId())).map(row -> row.id().toString()).toList();
            urges = own.isEmpty() ? Map.of() : sqlMapper.lastUrges(actor.tenantId(), own).stream()
                    .collect(Collectors.toMap(row -> row.getString("application_id"), row -> row.getTimestamp("urged_at").toInstant()));
        }

        private static Map<String, List<SqlRow>> group(List<SqlRow> rows) { return rows.stream().collect(Collectors.groupingBy(row -> row.getString("instance_id"))); }

        /** 单份申请的损坏数据只影响自己这一项，不能让其他异常也查不出来。 */
        private List<Item> diagnose(Subject subject, ApprovalDiagnosisParameters query) {
            List<Item> found;
            try { found = facts(subject); }
            catch (DomainException | IllegalArgumentException | IllegalStateException | ClassCastException failure) {
                try (var scope = DiagnosticContext.forBusiness(actor.tenantId(), subject.businessNo(), subject.instanceId(), null).open()) {
                    LOG.error("Approval diagnosis evidence is unreadable, errorCode={}", Reason.EVIDENCE_UNREADABLE, failure);
                }
                found = List.of(item(subject, Reason.EVIDENCE_UNREADABLE, null, subject.submittedAt(), List.of()));
            }
            return found.stream().filter(item -> query.includes(item.reason())).toList();
        }

        private List<Item> facts(Subject subject) {
            var instance = subject.instanceId() == null ? null : instances.get(subject.instanceId());
            var state = ApprovalDiagnosis.instance(new ApprovalDiagnosis.InstanceFacts(subject.roundStatus() != null,
                    SubmissionRound.Status.IN_APPROVAL.name().equals(subject.roundStatus()),
                    subject.parentStatus() == null || ApplicationStatus.IN_APPROVAL.name().equals(subject.parentStatus()),
                    instance != null, instance != null && bound(subject, instance), instance != null && instance.isSuspended()));
            if (state.isPresent()) {
                // 子流程随根申请一起暂停、恢复或终止，只有根申请提供运行控制。
                boolean controllable = subject.parentId() == null && Set.of(Reason.INSTANCE_MISSING, Reason.PAUSED).contains(state.get());
                return List.of(item(subject, state.get(), null, subject.submittedAt(), controllable ? List.of(Action.INSTANCE_CONTROL) : List.of()));
            }
            var result = new ArrayList<Item>();
            var open = pending.getOrDefault(subject.instanceId(), List.of());
            for (var task : open) task(subject, task).ifPresent(result::add);
            int waits = waits(subject, result);
            if (open.isEmpty() && waits == 0) {
                result.add(item(subject, ApprovalDiagnosis.idle(children.getOrDefault(subject.instanceId(), List.of()).size()), null, subject.submittedAt(), List.of()));
            }
            return result;
        }

        private boolean bound(Subject subject, ProcessInstance instance) {
            var values = instance.getProcessVariables(); String tenant = instance.getTenantId();
            return (tenant == null || tenant.isEmpty() || tenant.equals(actor.tenantId())) && actor.tenantId().equals(values.get("tenantId"))
                    && subject.id().toString().equals(values.get("applicationId")) && Integer.valueOf(subject.roundNo()).equals(values.get("roundNo"))
                    && instance.getProcessDefinitionId().equals(subject.runtimeDefinitionId());
        }

        private Optional<Item> task(Subject subject, Task task) {
            Set<String> users = new HashSet<>(), roles = new HashSet<>();
            boolean candidates = false;
            for (var link : task.getIdentityLinks()) {
                if (!IdentityLinkType.CANDIDATE.equals(link.getType())) continue;
                candidates = true;
                if (task.getAssignee() != null) continue;
                if (link.getUserId() != null) users.add(link.getUserId());
                if (link.getGroupId() != null) roles.add(link.getGroupId());
            }
            if (task.getAssignee() != null) users.add(task.getAssignee());
            var eligible = people.members(users, roles);
            boolean restricted = constrained.contains(task.getProcessInstanceId());
            var allowed = restricted && !eligible.isEmpty() ? responsibilities.allowedTargets(task, eligible) : eligible;
            boolean proxied = allowed.isEmpty() && !eligible.isEmpty() && !sqlMapper.proxiedPrincipals(actor.tenantId(), eligible, Timestamp.from(now)).isEmpty();
            Instant dueAt = task.getDueDate() == null ? null : task.getDueDate().toInstant();
            var reason = ApprovalDiagnosis.task(new ApprovalDiagnosis.TaskFacts(task.getAssignee(), candidates, people.resolvable(roles), eligible, allowed, proxied, dueAt), now);
            if (reason.isEmpty()) return Optional.empty();
            var actions = new ArrayList<Action>();
            // 项目会签名单由提交时依据固定，诊断不能成为改派它的旁路。
            if (!restricted || !responsibilities.fixedProjectMembers(task)) actions.add(Action.REASSIGN);
            Instant nextUrgeAt = null;
            boolean canUrge = reason.get() == Reason.TASK_OVERDUE && subject.applicant().equals(actor.userId()) && allowed.stream().anyMatch(user -> !user.equals(actor.userId()));
            if (canUrge) {
                var last = urges.get(subject.id().toString());
                if (last != null && last.plus(urgeInterval).isAfter(now)) nextUrgeAt = last.plus(urgeInterval);
                else actions.add(Action.URGE);
            }
            return Optional.of(new Item(subject.id() + ":" + task.getId(), reason.get().kind(), reason.get(), subject.id(), subject.businessNo(), subject.title(),
                    subject.processKey(), subject.definitionVersion(), subject.roundNo(), task.getTaskDefinitionKey(), task.getName(), task.getId(), task.getAssignee(),
                    allowed.stream().sorted().limit(MAX_LISTED_USERS).toList(), allowed.size(), task.getCreateTime().toInstant(), dueAt, null, List.copyOf(actions), nextUrgeAt));
        }

        /** 等待原因以实际登记为准；同一节点可能与其他分支的人工任务同时存在。 */
        private int waits(Subject subject, List<Item> result) {
            int count = 0; String instanceId = subject.instanceId();
            for (var row : timers.getOrDefault(instanceId, List.of())) {
                var node = node(subject, row.getString("node_id"));
                if (node == null || node.type() != DefinitionModels.NodeType.TIMER_WAIT) continue;
                count++; result.add(wait(subject, "FAILED".equals(row.getString("state")) ? Reason.TIMER_FAILED : Reason.TIMER, node.id(), node.name(), row, instant(row, "due_at"), null));
            }
            for (var row : events.getOrDefault(instanceId, List.of())) {
                var node = node(subject, row.getString("node_id"));
                if (node == null || node.type() != DefinitionModels.NodeType.EVENT_WAIT) continue;
                count++; result.add(wait(subject, Reason.EVENT, node.id(), node.name(), row, null, null));
            }
            for (var row : services.getOrDefault(instanceId, List.of())) {
                var node = node(subject, row.getString("node_id"));
                count++; result.add(wait(subject, ApprovalDiagnosis.service(row.getString("status")), row.getString("node_id"), node == null ? row.getString("node_id") : node.name(), row, null, null));
            }
            for (var row : children.getOrDefault(instanceId, List.of())) {
                if (!ApplicationStatus.IN_APPROVAL.name().equals(row.getString("status"))) continue;
                count++; result.add(wait(subject, Reason.CHILD_PROCESS, row.getString("node_id"), row.getString("node_name"), row, null, UUID.fromString(row.getString("child_application_id"))));
            }
            return count;
        }

        private DefinitionModels.Node node(Subject subject, String nodeId) {
            return graphs.computeIfAbsent(subject.processKey() + ":" + subject.definitionVersion(),
                    key -> definitions.findPublished(actor.tenantId(), subject.processKey(), subject.definitionVersion()).map(value -> value.graph()))
                    .map(graph -> graph.node(nodeId)).orElse(null);
        }

        private Item wait(Subject subject, Reason reason, String nodeId, String nodeName, SqlRow row, Instant dueAt, UUID related) {
            return new Item(subject.id() + ":" + reason + ":" + nodeId + (related == null ? "" : ":" + related), reason.kind(), reason, subject.id(), subject.businessNo(), subject.title(),
                    subject.processKey(), subject.definitionVersion(), subject.roundNo(), nodeId, nodeName, null, null, List.of(), 0, instant(row, "created_at"), dueAt, related, List.of(), null);
        }

        private Item item(Subject subject, Reason reason, String nodeId, Instant since, List<Action> actions) {
            return new Item(subject.id() + ":" + reason, reason.kind(), reason, subject.id(), subject.businessNo(), subject.title(), subject.processKey(), subject.definitionVersion(),
                    subject.roundNo(), nodeId, null, null, null, List.of(), 0, since, null, subject.parentId(), actions, null);
        }

        private static Instant instant(SqlRow row, String column) { return row.getTimestamp(column) == null ? null : row.getTimestamp(column).toInstant(); }
    }

    /**
     * 一次请求内同一角色只解析一次；目录全部来自本地数据库，不访问外部身份源。
     * @author owlzhangfq@gmail.com
     */
    private final class DirectoryView {
        private final String tenantId;
        private final Map<String, List<String>> byRole = new HashMap<>();
        private final Map<Set<String>, Boolean> resolvable = new HashMap<>();
        private Set<String> approvers;

        private DirectoryView(String tenantId) { this.tenantId = tenantId; }

        private List<String> members(Set<String> users, Set<String> roles) {
            if (approvers == null) approvers = new LinkedHashSet<>(directory.approvers(tenantId));
            var selected = new HashSet<>(users);
            for (String role : roles) selected.addAll(byRole.computeIfAbsent(role, key -> directory.members(tenantId, Set.of(), Set.of(key))));
            return approvers.stream().filter(selected::contains).toList();
        }

        private boolean resolvable(Collection<String> roles) { return resolvable.computeIfAbsent(Set.copyOf(roles), key -> directory.resolvable(tenantId, key)); }
    }

    /**
     * 扫描到的在审申请及其当前轮次；轮次缺失时 roundStatus 为空。
     * @author owlzhangfq@gmail.com
     */
    private record Subject(UUID id, String businessNo, String title, String processKey, long definitionVersion, int roundNo, String applicant, Instant createdAt,
                           String runtimeDefinitionId, String instanceId, String roundStatus, Instant submittedAt, UUID parentId, String parentStatus) {
        private static Subject of(SqlRow row) {
            String parent = row.getString("parent_application_id");
            return new Subject(UUID.fromString(row.getString("id")), row.getString("business_no"), row.getString("title"), row.getString("process_key"), row.getLong("definition_version"),
                    row.getInt("round_no"), row.getString("created_by"), row.getTimestamp("created_at").toInstant(), row.getString("runtime_definition_id"), row.getString("process_instance_id"),
                    row.getString("round_status"), row.getTimestamp("submitted_at").toInstant(), parent == null ? null : UUID.fromString(parent), row.getString("parent_status"));
        }
    }

    /**
     * observedAt 是全部事实的读取时间；nextCursor 非空表示还有申请没有检查，即使本页没有异常。
     * @author owlzhangfq@gmail.com
     */
    public record Page(Instant observedAt, List<Item> items, int scannedApplications, String nextCursor) { }

    /**
     * approvers 最多列出 10 人，总数见 approverCount；不返回表单内容和意见。relatedApplicationId 指向相关的父申请或子申请。
     * @author owlzhangfq@gmail.com
     */
    public record Item(String key, ApprovalDiagnosis.Kind kind, Reason reason, UUID applicationId, String businessNo, String title, String processKey, long definitionVersion,
                       int roundNo, String nodeId, String nodeName, String taskId, String assignee, List<String> approvers, int approverCount, Instant since, Instant dueAt,
                       UUID relatedApplicationId, List<Action> actions, Instant nextUrgeAt) { }
}
