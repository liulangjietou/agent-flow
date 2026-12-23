package io.agentflow.approval.process;

import io.agentflow.common.ErrorCode;
import io.agentflow.approval.model.TaskAction;
import io.agentflow.approval.repository.ApplicationRepository;
import io.agentflow.approval.service.TaskRecipientDirectory;
import io.agentflow.common.DomainException;
import io.agentflow.common.JsonUtil;
import io.agentflow.definition.ApprovalResponsibilityPolicy;
import io.agentflow.expense.ExpenseSelfApprovalAudit;
import io.agentflow.expense.ExpenseSelfApprovalBindings;
import io.agentflow.expense.ExpenseSelfApprovalSnapshot;
import io.agentflow.expense.ExpenseProcessPolicy;
import io.agentflow.organization.LocalOrganizationDirectory;
import org.flowable.engine.TaskService;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.delegate.DelegateExecution;
import org.flowable.task.service.delegate.DelegateTask;
import org.flowable.task.service.delegate.TaskListener;
import org.flowable.task.api.Task;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * 从原申请及本轮实际批准历史冻结职责约束；业务规则由领域对象表示，引擎事实在此读取。
 * @author owlzhangfq@gmail.com
 */
@Component("flowableApprovalResponsibilities")
public class FlowableApprovalResponsibilities implements TaskListener {
    public static final String SNAPSHOT_PREFIX = "agentflowApprovalResponsibilities_";
    public static final String DECISIONS_PREFIX = "agentflowApprovedSubjects_";
    private static final String PRIOR_APPROVERS = "agentflowPriorApprovers";
    /** 按名称保存职责约束的变量；另有以 SNAPSHOT_PREFIX 开头的节点快照。供批量读取时先筛出需要逐项核对的实例。 */
    public static final List<String> CONSTRAINT_VARIABLES = List.of(PRIOR_APPROVERS, ExpenseSelfApprovalBindings.VARIABLE);
    private final ApplicationRepository applications;
    private final TaskRecipientDirectory directory;
    private final FlowableOrganizationMembers organization;
    private final TaskService tasks;
    private final RuntimeService runtime;
    private final JsonUtil json;
    private final ExpenseSelfApprovalAudit expenseAudit;

    /** 共用原目录解析，避免职责规则复制主管链或任职资格的判断。 */
    public FlowableApprovalResponsibilities(ApplicationRepository applications, TaskRecipientDirectory directory,
            FlowableOrganizationMembers organization, TaskService tasks, RuntimeService runtime, JsonUtil json,
            ExpenseSelfApprovalAudit expenseAudit) {
        this.applications = applications; this.directory = directory; this.organization = organization;
        this.tasks = tasks; this.runtime = runtime; this.json = json;
        this.expenseAudit = expenseAudit;
    }

    /**
     * 只由发布器给被引用的人工节点安装完成监听；引擎取消任务不会触发完成事件。
     * 历史查询在当前命令内尚未刷新，因此在推进之前把实际批准人同事务保存到本实例。
     */
    @Override
    public void notify(DelegateTask task) {
        if (ExpenseBudgetReviewProgress.automatic(task)) return;
        if (!TaskListener.EVENTNAME_COMPLETE.equals(task.getEventName()) || task.getAssignee() == null) throw invalidScope();
        if (task.getTenantId() == null || !task.getTenantId().equals(task.getVariable("tenantId"))) throw invalidScope();
        // 会签中的反对票同样完成任务，但不是批准。
        if (TaskAction.REJECT.name().equals(task.getVariable("lastAction"))) return;
        recordParticipant(task.getProcessInstanceId(), task.getTaskDefinitionKey(), task.getAssignee());
    }

    /** 已明确签收纸件也是实际财务办理，不能在尚未点同意时改去完成并行业务审批。 */
    public void recordExpenseReceipt(Task task, String receivedBy) {
        var expense = expenseSnapshot(task);
        if (expense == null) return;
        if (expense.node(task.getTaskDefinitionKey()).stage() != ExpenseProcessPolicy.Stage.RECEIPT) throw invalidScope();
        recordParticipant(task.getProcessInstanceId(), task.getTaskDefinitionKey(), receivedBy);
    }

    /** 追加审批人时，原审批人的同意计入本节点批准人，并且不能再次取得同一任务。 */
    public void recordPriorApproval(Task task, String subject) {
        var subjects = new TreeSet<>(priorApprovers(task));
        subjects.add(subject);
        tasks.setVariableLocal(task.getId(), PRIOR_APPROVERS, json.write(new Decisions(List.copyOf(subjects))));
        tasks.addUserIdentityLink(task.getId(), subject, FlowableProxyParticipation.PRIOR_APPROVER_LINK);
        recordParticipant(task.getProcessInstanceId(), task.getTaskDefinitionKey(), subject);
    }

    /** 本任务上已经同意并追加他人的审批人，没有追加过时为空。 */
    public List<String> priorApprovers(Task task) {
        return tasks.getVariableLocal(task.getId(), PRIOR_APPROVERS) instanceof String stored ? json.read(stored, Decisions.class).subjects() : List.of();
    }

    /** 退回后节点重新办理，旧批准人不再约束后续选人。 */
    void clearApprovals(String processInstanceId, String nodeId) { runtime.removeVariableLocal(processInstanceId, DECISIONS_PREFIX + nodeId); }

    private void recordParticipant(String processInstanceId, String nodeId, String subject) {
        String variable = DECISIONS_PREFIX + nodeId;
        var subjects = new TreeSet<String>();
        if (runtime.getVariableLocal(processInstanceId, variable) instanceof String stored) subjects.addAll(json.read(stored, Decisions.class).subjects());
        subjects.add(subject);
        runtime.setVariableLocal(processInstanceId, variable, json.write(new Decisions(List.copyOf(subjects))));
    }

    /** 受控发布表达式的参数均为规范布尔值和 Base64 字面量，不接收表单表达式。 */
    public List<String> resolve(DelegateExecution execution, String encodedRule, boolean excludeApplicant, String encodedReferences) {
        return resolve(execution, encodedRule, excludeApplicant, encodedReferences, false);
    }

    /** 只供明确启用了费用策略的新发布表达式调用，缺少本轮快照时不得回退为动态选人。 */
    public List<String> resolveExpense(DelegateExecution execution, String encodedRule, boolean excludeApplicant, String encodedReferences) {
        return resolve(execution, encodedRule, excludeApplicant, encodedReferences, true);
    }

    private List<String> resolve(DelegateExecution execution, String encodedRule, boolean excludeApplicant,
            String encodedReferences, boolean expensePolicy) {
        String tenant = execution.getTenantId();
        if (tenant == null || !tenant.equals(execution.getVariable("tenantId"))) throw invalidScope();
        String variable = SNAPSHOT_PREFIX + execution.getCurrentActivityId();
        if (execution.getVariableLocal(variable) instanceof String stored) return json.read(stored, Snapshot.class).candidateSubjects();
        String references = decode(encodedReferences);
        var policy = new ApprovalResponsibilityPolicy(excludeApplicant, references.isEmpty() ? List.of() : List.of(references.split(",", -1)));
        var excluded = new TreeSet<String>();
        if (policy.excludeApplicant()) {
            var application = applications.findById(tenant, UUID.fromString((String) execution.getVariable("applicationId")))
                    .orElseThrow(FlowableApprovalResponsibilities::invalidScope);
            excluded.add(application.createdBy());
        }
        for (String nodeId : policy.differentApproverFrom()) {
            Object decisions = execution.getVariable(DECISIONS_PREFIX + nodeId);
            if (decisions instanceof String stored) excluded.addAll(json.read(stored, Decisions.class).subjects());
        }
        String rule = decode(encodedRule);
        ExpenseSelfApprovalSnapshot expense = null;
        if (expensePolicy) {
            Object raw = execution.getVariable(ExpenseSelfApprovalBindings.VARIABLE);
            if (!(raw instanceof String text)) throw invalidScope();
            expense = json.read(text, ExpenseSelfApprovalSnapshot.class);
            requireExpenseScope(expense, tenant, execution.getVariable("applicationId"), execution.getVariable("roundNo"), execution.getProcessDefinitionId());
            if (!expense.node(execution.getCurrentActivityId()).rule().equals(rule)) throw invalidScope();
            excluded.addAll(expenseExcluded(expense, execution.getCurrentActivityId(), execution::getVariable));
        }
        var original = expense != null ? expense.node(execution.getCurrentActivityId()).candidateSubjects()
                : (io.agentflow.definition.FormAssigneePolicy.isFieldRule(rule) || LocalOrganizationDirectory.isLocalRule(rule))
                ? organization.resolve(execution, encodedRule)
                : directory.members(tenant, rule.startsWith("user:") ? Set.of(rule.substring(5)) : Set.of(),
                    rule.startsWith("role:") ? Set.of(rule.substring(5)) : Set.of());
        if (expense != null && original.stream().anyMatch(subject -> !directory.eligible(tenant, subject))) {
            throw new DomainException(ErrorCode.EXPENSE_APPROVER_UNAVAILABLE, "A frozen expense approver is no longer eligible");
        }
        if (expense != null && expense.node(execution.getCurrentActivityId()).stage() == ExpenseProcessPolicy.Stage.PROJECT_REVIEW
                && original.stream().anyMatch(excluded::contains)) {
            throw new DomainException(ErrorCode.APPROVAL_RESPONSIBILITY_CONFLICT, "A required project owner conflicts with approval responsibilities; the complete project review cannot start");
        }
        var members = original.stream().filter(subject -> !excluded.contains(subject)).distinct().sorted().toList();
        if (members.isEmpty()) throw new DomainException(ErrorCode.APPROVAL_RESPONSIBILITY_NO_MEMBERS, "No approvers remain after applying responsibility constraints");
        execution.setVariableLocal(variable, json.write(new Snapshot(policy, List.copyOf(excluded), members)));
        if (expense != null) {
            var application = applications.findById(tenant, expense.applicationId()).orElseThrow(FlowableApprovalResponsibilities::invalidScope);
            expenseAudit.record(application, expense, execution.getCurrentActivityId(), execution.getProcessInstanceId(), members);
        }
        return members;
    }

    /** 实际办理和变更责任人共享冻结约束，不因新增任职或后续发布而重新解释。 */
    public boolean allows(Task task, String subject) {
        if (priorApprovers(task).contains(subject)) return false;
        var snapshot = snapshot(task);
        if (snapshot != null && snapshot.excludedSubjects().contains(subject)) return false;
        var expense = expenseSnapshot(task);
        return expense == null || !expenseExcluded(expense, task.getTaskDefinitionKey(), key -> tasks.getVariable(task.getId(), key)).contains(subject);
    }

    /** 选择器一次读取本节点快照，避免逐个候选重复读取引擎变量。 */
    public List<String> allowedTargets(Task task, List<String> subjects) {
        var snapshot = snapshot(task);
        var excluded = new TreeSet<>(priorApprovers(task));
        if (snapshot != null) excluded.addAll(snapshot.excludedSubjects());
        var expense = expenseSnapshot(task);
        if (expense != null) excluded.addAll(expenseExcluded(expense, task.getTaskDefinitionKey(), key -> tasks.getVariable(task.getId(), key)));
        return subjects.stream().filter(subject -> !excluded.contains(subject)).toList();
    }

    /** 冲突不能通过转交、委派和加签成为新的合法责任。 */
    public void requireAllowed(Task task, String subject) {
        if (!allows(task, subject)) throw new DomainException(ErrorCode.APPROVAL_RESPONSIBILITY_CONFLICT, "The selected user conflicts with the frozen approval responsibilities");
    }

    /** 项目责任取自本轮冻结职责，不能通过通用会签成员入口删改。 */
    public boolean fixedProjectMembers(Task task) {
        var expense = expenseSnapshot(task);
        return expense != null && expense.node(task.getTaskDefinitionKey()).stage() == io.agentflow.expense.ExpenseProcessPolicy.Stage.PROJECT_REVIEW;
    }

    private Snapshot snapshot(Task task) {
        Object value = tasks.getVariable(task.getId(), SNAPSHOT_PREFIX + task.getTaskDefinitionKey());
        return value == null ? null : json.read((String) value, Snapshot.class);
    }

    private ExpenseSelfApprovalSnapshot expenseSnapshot(Task task) {
        Object value = tasks.getVariable(task.getId(), ExpenseSelfApprovalBindings.VARIABLE);
        if (value == null) return null;
        var expense = json.read((String) value, ExpenseSelfApprovalSnapshot.class);
        requireExpenseScope(expense, task.getTenantId(), tasks.getVariable(task.getId(), "applicationId"),
                tasks.getVariable(task.getId(), "roundNo"), task.getProcessDefinitionId());
        return expense;
    }

    private static void requireExpenseScope(ExpenseSelfApprovalSnapshot snapshot, String tenant, Object applicationId,
            Object roundNo, String definitionId) {
        if (!snapshot.tenantId().equals(tenant) || !snapshot.applicationId().toString().equals(applicationId)
                || !(roundNo instanceof Number round) || round.intValue() != snapshot.roundNo()
                || !snapshot.runtimeDefinitionId().equals(definitionId)) throw invalidScope();
    }

    private Set<String> expenseExcluded(ExpenseSelfApprovalSnapshot snapshot, String nodeId,
            java.util.function.Function<String, Object> variables) {
        var excluded = new TreeSet<String>(); excluded.add(snapshot.initiator().subject());
        for (String other : snapshot.conflictingNodes(nodeId)) {
            if (variables.apply(DECISIONS_PREFIX + other) instanceof String value) {
                excluded.addAll(json.read(value, Decisions.class).subjects());
            }
        }
        return excluded;
    }

    private static String decode(String value) { return new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8); }
    private static DomainException invalidScope() { return new DomainException(ErrorCode.APPROVAL_RESPONSIBILITY_SCOPE_INVALID, "Approval responsibility scope is invalid"); }

    /**
     * 保留原规则、排除依据的人员集合与实际候选，供当前授权和历史责任核对。
     * @author owlzhangfq@gmail.com
     */
    public record Snapshot(ApprovalResponsibilityPolicy policy, List<String> excludedSubjects, List<String> candidateSubjects) {
        public Snapshot { excludedSubjects = List.copyOf(excludedSubjects); candidateSubjects = List.copyOf(candidateSubjects); }
    }

    /**
     * 一轮内某个人工节点的实际批准人员；失败回滚、取消和委派回交不产生此事实。
     * @author owlzhangfq@gmail.com
     */
    public record Decisions(List<String> subjects) {
        public Decisions { subjects = List.copyOf(subjects); }
    }
}
