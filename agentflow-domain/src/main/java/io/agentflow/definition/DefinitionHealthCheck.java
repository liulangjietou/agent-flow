package io.agentflow.definition;

import io.agentflow.expense.ExpenseProjectApprovalPolicy;
import io.agentflow.expense.ExpenseSplitRiskPolicy;
import io.agentflow.form.FormSchema;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import static io.agentflow.definition.DefinitionModels.*;

/**
 * 把发布检查的结果整理成可定位的体检项，并补充结构校验不覆盖的风险。
 * 阻断项只来自发布时同样执行的错误，本类不会单独决定能否发布。
 * @author owlzhangfq@gmail.com
 */
public final class DefinitionHealthCheck {
    private final BranchCoverageAnalyzer coverage = new BranchCoverageAnalyzer();

    /**
     * BLOCKING 与发布错误一致；WARNING 已能确定存在风险；UNVERIFIED 取决于运行时数据，需要补样本核对。
     * @author owlzhangfq@gmail.com
     */
    public enum Level { BLOCKING, WARNING, UNVERIFIED }

    /**
     * 规则编号稳定，targetId 是节点或连线，relatedIds 是相关节点、连线或字段。
     * sampleValue 为触发条件的精确示例，未填写用 missingValue 单独表达；detail 保留错误中的字符位置等补充信息。
     * @author owlzhangfq@gmail.com
     */
    public record Finding(Level level, String rule, String targetId, String fieldKey, List<String> relatedIds, String sampleValue, boolean missingValue, String detail) {
        public Finding { relatedIds = List.copyOf(relatedIds); }
        private static Finding of(Level level, String rule, String targetId, String fieldKey, List<String> relatedIds) {
            return new Finding(level, rule, targetId, fieldKey, relatedIds, null, false, null);
        }
    }

    /**
     * samples 是阈值本身及其两侧的实际走向，供业务人员核对“大于”与“大于等于”。
     * @author owlzhangfq@gmail.com
     */
    public record Report(List<Finding> findings, List<BranchCoverageAnalyzer.Sample> samples) {
        public Report { findings = List.copyOf(findings); samples = List.copyOf(samples); }
    }

    /** 结构不成立时其余规则没有可靠前提，只整理错误。 */
    public Report blocked(Graph graph, FormSchema schema, List<String> errors) {
        return new Report(errors.stream().map(error -> blocking(graph, schema, error)).toList(), List.of());
    }

    /**
     * 图已通过结构校验。members 返回规则当前的有效成员，空值表示要到提交时才能确定；
     * 调用方无权读取目录时传 null，此时不对人员作任何结论。
     */
    public Report check(Graph graph, FormSchema schema, List<String> errors, List<BranchCoverageAnalyzer.Diagnostic> diagnostics,
                        Function<String, Optional<Set<String>>> members) {
        var findings = new ArrayList<Finding>();
        String gap = BranchCoverageAnalyzer.Code.BRANCH_COVERAGE_GAP.name() + ":";
        errors.stream().filter(error -> !error.startsWith(gap)).map(error -> blocking(graph, schema, error)).forEach(findings::add);
        for (var issue : diagnostics) {
            var level = issue.severity() == BranchCoverageAnalyzer.Severity.ERROR ? Level.BLOCKING
                    : issue.code() == BranchCoverageAnalyzer.Code.BRANCH_COVERAGE_UNPROVEN ? Level.UNVERIFIED : Level.WARNING;
            var related = issue.code() == BranchCoverageAnalyzer.Code.BRANCH_COVERAGE_UNPROVEN ? List.copyOf(conditionFields(graph, issue.gatewayId())) : issue.edgeIds();
            findings.add(new Finding(level, issue.code().name(), issue.gatewayId(), issue.field().isEmpty() ? null : issue.field(), related, issue.sampleValue(), issue.missingValue(), null));
        }
        for (var node : graph.nodes()) if (node.type() == NodeType.USER_TASK) approver(graph, node, members).forEach(findings::add);
        if (schema != null) findings.addAll(editing(graph, schema));
        var samples = new ArrayList<BranchCoverageAnalyzer.Sample>();
        for (var node : graph.nodes()) {
            if (node.type() != NodeType.EXCLUSIVE_GATEWAY || outgoing(graph, node.id()).size() < 2) continue;
            // 跨单金额只在提交时按历史单据累计，本单金额的走向不能代表实际结果。
            var own = node.properties().containsKey(ExpenseSplitRiskPolicy.GATEWAY_PROPERTY) ? List.<BranchCoverageAnalyzer.Sample>of() : coverage.samples(graph, schema, node.id());
            samples.addAll(own);
            boolean reported = diagnostics.stream().anyMatch(issue -> issue.gatewayId().equals(node.id()) && issue.code() == BranchCoverageAnalyzer.Code.BRANCH_COVERAGE_UNPROVEN);
            if (own.isEmpty() && !reported) findings.add(Finding.of(Level.UNVERIFIED, "BRANCH_SAMPLE_REQUIRED", node.id(), null, List.copyOf(conditionFields(graph, node.id()))));
            if (schema != null) findings.addAll(branchFields(graph, schema, node.id()));
        }
        return new Report(findings, samples);
    }

    private static Finding blocking(Graph graph, FormSchema schema, String error) {
        int separator = error.indexOf(':');
        if (separator < 0) return Finding.of(Level.BLOCKING, error, null, null, List.of());
        String rule = error.substring(0, separator), rest = error.substring(separator + 1);
        if (known(graph, rest)) return Finding.of(Level.BLOCKING, rule, rest, null, List.of());
        int first = rest.indexOf(':'), last = rest.lastIndexOf(':');
        // 标识不含冒号的常见形式：连线:字符位置，或 字段:节点。
        if (first > 0 && known(graph, rest.substring(0, last))) return new Finding(Level.BLOCKING, rule, rest.substring(0, last), null, List.of(), null, false, rest.substring(last + 1));
        if (first > 0 && known(graph, rest.substring(first + 1)) && declared(schema, rest.substring(0, first))) {
            return Finding.of(Level.BLOCKING, rule, rest.substring(first + 1), rest.substring(0, first), List.of());
        }
        return new Finding(Level.BLOCKING, rule, null, null, List.of(), null, false, rest);
    }

    private static boolean known(Graph graph, String id) { return graph.node(id) != null || graph.edges().stream().anyMatch(edge -> edge.id().equals(id)); }
    private static boolean declared(FormSchema schema, String key) { return schema != null && schema.fields().stream().anyMatch(field -> field.key().equals(key)); }

    /**
     * 职责互斥只作提醒：前序任务可以转交，实际批准人不一定是配置的候选人。
     * 名单为空的规则由发布引用检查阻断，不在这里重复判断。
     */
    private static List<Finding> approver(Graph graph, Node node, Function<String, Optional<Set<String>>> members) {
        String rule = node.properties().get("assigneeRule");
        boolean byField = FormAssigneePolicy.isFieldRule(rule);
        if (members == null && !byField) return List.of();
        var own = byField || ExpenseProjectApprovalPolicy.isRule(rule) ? Optional.<Set<String>>empty() : members.apply(rule);
        if (own.isEmpty()) return List.of(Finding.of(Level.UNVERIFIED, "ASSIGNEE_DECIDED_AT_RUNTIME", node.id(), byField ? FormAssigneePolicy.parse(rule).fieldKey() : null, List.of()));
        var policy = ApprovalResponsibilityPolicy.fromProperties(node.properties());
        if (!policy.enabled() || own.get().isEmpty()) return List.of();
        var always = executedBefore(graph).get(node.id());
        var certain = new HashSet<String>();
        var known = new ArrayList<Exclusion>(); var all = new ArrayList<Exclusion>();
        if (policy.excludeApplicant()) { known.add(new Exclusion(own.get(), false)); all.add(known.get(0)); }
        for (String id : policy.differentApproverFrom()) {
            var previous = graph.node(id); String previousRule = previous.properties().get("assigneeRule");
            var candidates = FormAssigneePolicy.isFieldRule(previousRule) || ExpenseProjectApprovalPolicy.isRule(previousRule) ? Optional.<Set<String>>empty() : members.apply(previousRule);
            var approval = previous.approvalPolicy();
            boolean several = approval.mode() == ApprovalMode.ALL || approval.mode() == ApprovalMode.PERCENT;
            all.add(new Exclusion(candidates.orElse(own.get()), several));
            if (candidates.isEmpty()) continue;
            known.add(new Exclusion(candidates.get(), several));
            boolean everyone = candidates.get().size() == 1 || approval.mode() == ApprovalMode.ALL && !ApprovalResponsibilityPolicy.fromProperties(previous.properties()).enabled();
            if (everyone && always.contains(id)) certain.addAll(candidates.get());
        }
        var related = policy.differentApproverFrom();
        if (certain.containsAll(own.get())) return List.of(Finding.of(Level.WARNING, "APPROVER_ALWAYS_EXCLUDED", node.id(), null, related));
        if (canExclude(own.get(), known)) return List.of(Finding.of(Level.WARNING, "APPROVER_MAY_BE_EXCLUDED", node.id(), null, related));
        return canExclude(own.get(), all) ? List.of(Finding.of(Level.UNVERIFIED, "APPROVER_EXCLUSION_UNKNOWN", node.id(), null, related)) : List.of();
    }

    /**
     * 一个排除来源；several 为真时可同时排除多人，否则最多排除其中一人。
     * @author owlzhangfq@gmail.com
     */
    private record Exclusion(Set<String> subjects, boolean several) { }

    /** 能否让每位候选人都被某个来源排除；单人来源各用一次，按二分匹配求解。 */
    private static boolean canExclude(Set<String> candidates, List<Exclusion> sources) {
        var remaining = candidates.stream().filter(subject -> sources.stream().noneMatch(source -> source.several() && source.subjects().contains(subject))).toList();
        var single = sources.stream().filter(source -> !source.several()).toList();
        if (remaining.size() > single.size()) return false;
        var matched = new HashMap<Integer, String>();
        return remaining.stream().allMatch(subject -> assign(subject, single, matched, new HashSet<>()));
    }
    private static boolean assign(String subject, List<Exclusion> sources, Map<Integer, String> matched, Set<Integer> visited) {
        for (int index = 0; index < sources.size(); index++) {
            if (!sources.get(index).subjects().contains(subject) || !visited.add(index)) continue;
            String current = matched.get(index);
            if (current == null || assign(current, sources, matched, visited)) { matched.put(index, subject); return true; }
        }
        return false;
    }

    /** 每个节点之前必然执行过的节点；并行汇合等待全部分支，其他汇合只能保证共同部分。 */
    private static Map<String, Set<String>> executedBefore(Graph graph) {
        var before = new HashMap<String, Set<String>>();
        var remaining = new LinkedHashSet<>(graph.nodes().stream().map(Node::id).toList());
        while (!remaining.isEmpty()) {
            for (String id : List.copyOf(remaining)) {
                var parents = graph.edges().stream().filter(edge -> edge.target().equals(id)).map(Edge::source).toList();
                if (!before.keySet().containsAll(parents)) continue;
                Set<String> result = null;
                for (String parent : parents) {
                    var path = new HashSet<>(before.get(parent)); path.add(parent);
                    if (result == null) result = path;
                    else if (graph.node(id).type() == NodeType.PARALLEL_GATEWAY) result.addAll(path);
                    else result.retainAll(path);
                }
                before.put(id, result == null ? Set.of() : result);
                remaining.remove(id);
            }
        }
        return before;
    }

    /** 审批中填写字段会触发显示条件；牵连到无权填写的字段时，保存会被拒绝。 */
    private static List<Finding> editing(Graph graph, FormSchema schema) {
        var findings = new ArrayList<Finding>();
        var dependencies = schema.dependencies();
        for (var node : graph.nodes()) {
            for (var field : schema.grantedFields(node.id())) {
                var locked = schema.fields().stream().filter(other -> other.visibleWhen() != null && other.calculation() == null && !other.editableAt(node.id())
                        && dependencies.get(other.key()).contains(field.key())).map(FormSchema.Field::key).toList();
                if (!locked.isEmpty()) findings.add(Finding.of(Level.WARNING, "EDIT_AFFECTS_LOCKED_FIELD", node.id(), field.key(), locked));
                var hidden = schema.fields().stream().filter(other -> field.visibleWhen() != null && dependencies.get(field.key()).contains(other.key())
                        && other.visibility(Set.of(node.id())).restrictsReading()).map(FormSchema.Field::key).toList();
                if (!hidden.isEmpty()) findings.add(Finding.of(Level.WARNING, "EDIT_DEPENDS_ON_HIDDEN_FIELD", node.id(), field.key(), hidden));
            }
        }
        return findings;
    }

    private static List<Finding> branchFields(Graph graph, FormSchema schema, String gateway) {
        var findings = new ArrayList<Finding>();
        var dependencies = schema.dependencies();
        var conditions = conditions(graph, gateway);
        var checked = new HashSet<String>();
        conditions.forEach(condition -> checked.addAll(ConditionFields.presenceChecked(condition)));
        boolean fallback = outgoing(graph, gateway).stream().anyMatch(Edge::defaultBranch);
        var later = reachable(graph, gateway).stream().map(graph::node).filter(node -> node.type() == NodeType.USER_TASK).toList();
        for (var field : schema.fields()) {
            if (conditions.stream().noneMatch(condition -> ConditionFields.of(condition).contains(field.key()))) continue;
            // 没有默认分支时，未填写造成的遗漏已由分支覆盖检查报告。
            if (fallback && !checked.contains(field.key()) && (!field.required() || field.visibleWhen() != null)) {
                findings.add(Finding.of(Level.WARNING, "CONDITION_FIELD_MAY_BE_MISSING", gateway, field.key(), List.of()));
            }
            var editors = later.stream().filter(node -> schema.fields().stream().anyMatch(other -> other.editableAt(node.id())
                    && (other.key().equals(field.key()) || dependencies.get(field.key()).contains(other.key())))).map(Node::id).toList();
            if (!editors.isEmpty()) findings.add(Finding.of(Level.WARNING, "CONDITION_FIELD_EDITED_AFTER_BRANCH", gateway, field.key(), editors));
        }
        return findings;
    }

    private static List<Edge> outgoing(Graph graph, String id) { return graph.edges().stream().filter(edge -> edge.source().equals(id)).toList(); }
    private static List<ConditionAst> conditions(Graph graph, String gateway) {
        var parser = new ConditionParser();
        return outgoing(graph, gateway).stream().filter(edge -> !edge.defaultBranch()).map(edge -> parser.parse(edge.condition(), graph.conditionLanguageVersion())).toList();
    }
    private static Set<String> conditionFields(Graph graph, String gateway) {
        var fields = new LinkedHashSet<String>();
        conditions(graph, gateway).forEach(condition -> fields.addAll(ConditionFields.of(condition)));
        return fields;
    }
    private static Set<String> reachable(Graph graph, String source) {
        var visited = new LinkedHashSet<String>(); var pending = new ArrayDeque<>(outgoing(graph, source).stream().map(Edge::target).toList());
        while (!pending.isEmpty()) { String id = pending.removeFirst(); if (visited.add(id)) outgoing(graph, id).forEach(edge -> pending.addLast(edge.target())); }
        return visited;
    }
}
