package io.agentflow.definition;

import static io.agentflow.definition.DefinitionModels.*;
import static org.assertj.core.api.Assertions.assertThat;

import io.agentflow.definition.DefinitionHealthCheck.Finding;
import io.agentflow.definition.DefinitionHealthCheck.Level;
import io.agentflow.form.FieldCalculation;
import io.agentflow.form.FieldVisibility;
import io.agentflow.form.FormSchema;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * 体检只解释已有结论并提示风险：能确定的才算阻断或警告，依赖提交数据的单独标出。
 * @author owlzhangfq@gmail.com
 */
class DefinitionHealthCheckTest {
    private static final Map<String, Set<String>> DIRECTORY = Map.of("user:manager", Set.of("manager"), "user:bob", Set.of("bob"),
            "role:FINANCE", Set.of("fin1", "fin2"), "role:PAIR", Set.of("manager", "bob"));
    private static final Function<String, Optional<Set<String>>> MEMBERS = rule -> Optional.ofNullable(DIRECTORY.get(rule));
    private final DefinitionValidator validator = new DefinitionValidator();
    private final DefinitionHealthCheck health = new DefinitionHealthCheck();

    @Test
    void aSoundDefinitionHasNoFindings() {
        assertThat(findings(chain(review("a", "user:manager", Map.of()), review("b", "role:FINANCE", Map.of("differentApproverFrom", "a"))), null)).isEmpty();
    }

    @Test
    void responsibilityConflictsDistinguishCertainPossibleAndUnknown() {
        // 初审只有一人且必经，复核又要求不同人：按当前名单必然没有人。
        assertThat(only(findings(chain(review("a", "user:manager", Map.of()), review("b", "user:manager", Map.of("differentApproverFrom", "a"))), null)))
                .isEqualTo(new Finding(Level.WARNING, "APPROVER_ALWAYS_EXCLUDED", "b", null, List.of("a"), null, false, null));
        // 两人中只会有一人办理初审，复核恰好只剩他自己时才冲突。
        assertThat(only(findings(chain(review("a", "role:PAIR", Map.of()), review("b", "user:manager", Map.of("differentApproverFrom", "a"))), null)).rule()).isEqualTo("APPROVER_MAY_BE_EXCLUDED");
        assertThat(findings(chain(review("a", "role:PAIR", Map.of()), review("b", "role:PAIR", Map.of("differentApproverFrom", "a"))), null)).isEmpty();
        // 全员会签会排除全部成员；再加上发起人，两个来源也可能排除两名候选人。
        assertThat(only(findings(chain(review("a", "role:PAIR", Map.of("approvalMode", "ALL")), review("b", "role:PAIR", Map.of("differentApproverFrom", "a"))), null)).rule()).isEqualTo("APPROVER_ALWAYS_EXCLUDED");
        assertThat(only(findings(chain(review("a", "role:PAIR", Map.of()), review("b", "role:PAIR", Map.of("differentApproverFrom", "a", "excludeApplicant", "true"))), null)).rule()).isEqualTo("APPROVER_MAY_BE_EXCLUDED");
        assertThat(only(findings(chain(review("a", "user:manager", Map.of("excludeApplicant", "true"))), null)).rule()).isEqualTo("APPROVER_MAY_BE_EXCLUDED");
        var unknown = findings(chain(review("a", "role:SUPERVISOR", Map.of()), review("b", "user:manager", Map.of("differentApproverFrom", "a"))), null);
        assertThat(unknown).extracting(Finding::rule).containsExactly("ASSIGNEE_DECIDED_AT_RUNTIME", "APPROVER_EXCLUSION_UNKNOWN");
        assertThat(unknown).extracting(Finding::level).containsOnly(Level.UNVERIFIED);
    }

    @Test
    void anOptionalPredecessorOnlyMakesTheConflictPossible() {
        var nodes = List.of(node("start", NodeType.START), node("gate", NodeType.EXCLUSIVE_GATEWAY), review("a", "user:manager", Map.of()),
                node("merge", NodeType.EXCLUSIVE_GATEWAY), review("b", "user:manager", Map.of("differentApproverFrom", "a")), node("end", NodeType.END));
        var graph = new Graph(nodes, List.of(edge("s", "start", "gate"), new Edge("large", "gate", "a", "amount > 100"), new Edge("other", "gate", "merge", "", true),
                edge("am", "a", "merge"), edge("mb", "merge", "b"), edge("be", "b", "end")), 2);
        assertThat(only(findings(graph, new FormSchema(3, List.of(number("amount", true, null))))).rule()).isEqualTo("APPROVER_MAY_BE_EXCLUDED");
    }

    @Test
    void peopleAreNotJudgedWithoutPermissionToReadTheDirectory() {
        var graph = chain(review("a", "user:manager", Map.of()), review("b", "user:manager", Map.of("differentApproverFrom", "a")));
        assertThat(health.check(graph, null, List.of(), List.of(), null).findings()).isEmpty();
    }

    @Test
    void thresholdSamplesShowEqualBelowAboveAndMissingWithTheActualBranch() {
        var schema = new FormSchema(3, List.of(number("amount", false, null)));
        var report = report(branch("amount > 1000", "amount <= 1000 && amount > 500"), schema);
        assertThat(report.samples()).extracting(value -> (value.missingValue() ? "-" : value.value()) + ">" + value.edgeId())
                .containsExactly("499>other", "500>other", "750>second", "1000>second", "1001>first", "->other");
        assertThat(report.findings()).extracting(Finding::rule).containsExactly("CONDITION_FIELD_MAY_BE_MISSING");
        // 已明确判断是否填写时不再提醒。
        assertThat(report(branch("amount > 1000", "amount NOT_EXISTS"), schema).findings()).isEmpty();
    }

    @Test
    void branchesThatCannotBeEnumeratedAskForSamplesInsteadOfClaimingCoverage() {
        var schema = new FormSchema(3, List.of(number("amount", true, null), field("urgent", FormSchema.FieldType.BOOLEAN, true, null, null)));
        var report = report(branch("amount > 1000 && urgent == true", "amount > 5000"), schema);
        assertThat(report.samples()).isEmpty();
        assertThat(only(report.findings())).isEqualTo(new Finding(Level.UNVERIFIED, "BRANCH_SAMPLE_REQUIRED", "gate", null, List.of("amount", "urgent"), null, false, null));
        // 没有默认分支时沿用原有的“无法证明覆盖”，不重复提示。
        var graph = branch("amount > 1000 && urgent == true", "amount > 5000");
        var strict = new Graph(graph.nodes(), graph.edges().stream().map(edge -> edge.defaultBranch() ? new Edge(edge.id(), edge.source(), edge.target(), "amount < 1") : edge).toList(), 2);
        assertThat(only(report(strict, schema).findings()).rule()).isEqualTo("BRANCH_COVERAGE_UNPROVEN");
    }

    @Test
    void blockingItemsKeepTheirRuleTargetAndExactCounterexample() {
        var schema = new FormSchema(3, List.of(number("amount", true, null)));
        var graph = branch("amount > 1000", "amount < 1000");
        var strict = new Graph(graph.nodes(), graph.edges().stream().map(edge -> edge.defaultBranch() ? new Edge(edge.id(), edge.source(), edge.target(), "amount > 5000") : edge).toList(), 2);
        var gap = report(strict, schema).findings().stream().filter(item -> item.level() == Level.BLOCKING).toList();
        assertThat(only(gap)).isEqualTo(new Finding(Level.BLOCKING, "BRANCH_COVERAGE_GAP", "gate", "amount", List.of(), "1000", false, null));
        var broken = health.blocked(strict, schema, List.of("END_REQUIRED", "ASSIGNEE_NOT_AVAILABLE:x", "INVALID_CONDITION_AT:first:7", "FIELD_EDIT_UNSUPPORTED:amount:x", "RISK_FIELD_RESTRICTED:risk:r1"));
        assertThat(broken.findings()).extracting(item -> item.rule() + "|" + item.targetId() + "|" + item.fieldKey() + "|" + item.detail()).containsExactly(
                "END_REQUIRED|null|null|null", "ASSIGNEE_NOT_AVAILABLE|x|null|null", "INVALID_CONDITION_AT|first|null|7", "FIELD_EDIT_UNSUPPORTED|x|amount|null", "RISK_FIELD_RESTRICTED|null|null|risk:r1");
    }

    @Test
    void editingAFieldThatControlsLockedOrHiddenFieldsIsReported() {
        var schema = new FormSchema(3, List.of(field("kind", FormSchema.FieldType.BOOLEAN, true, null, Map.of("a", FieldVisibility.EDITABLE, "b", FieldVisibility.HIDDEN)),
                field("reason", FormSchema.FieldType.TEXT, true, "kind == true", null),
                field("note", FormSchema.FieldType.TEXT, false, "kind == true", Map.of("a", FieldVisibility.EDITABLE, "b", FieldVisibility.EDITABLE))));
        assertThat(findings(chain(review("a", "user:manager", Map.of()), review("b", "user:bob", Map.of())), schema)).extracting(item -> item.rule() + "|" + item.targetId() + "|" + item.fieldKey() + "|" + item.relatedIds())
                .containsExactly("EDIT_AFFECTS_LOCKED_FIELD|a|kind|[reason]", "EDIT_DEPENDS_ON_HIDDEN_FIELD|b|note|[kind]");
    }

    @Test
    void changingAnAmountAfterItsBranchWasChosenIsReportedThroughCalculations() {
        var total = new FormSchema.Field("total", "合计", FormSchema.FieldType.NUMBER, true, null, null, null, null, null, null, null, null, null, null,
                new FieldCalculation(FieldCalculation.Operation.SUM, List.of("amount"), null));
        var schema = new FormSchema(3, List.of(number("amount", true, Map.of("y", FieldVisibility.EDITABLE)), total));
        var found = findings(branch("total > 1000", "total > 500"), schema).stream().filter(item -> item.rule().equals("CONDITION_FIELD_EDITED_AFTER_BRANCH")).toList();
        assertThat(only(found)).isEqualTo(finding(Level.WARNING, "CONDITION_FIELD_EDITED_AFTER_BRANCH", "gate", "total", List.of("y")));
    }

    private static Finding finding(Level level, String rule, String target, String field, List<String> related) { return new Finding(level, rule, target, field, related, null, false, null); }
    private List<Finding> findings(Graph graph, FormSchema schema) { return report(graph, schema).findings(); }
    private DefinitionHealthCheck.Report report(Graph graph, FormSchema schema) {
        assertThat(validator.validate(graph, schema)).isEmpty();
        var diagnostics = new BranchCoverageAnalyzer().analyze(graph, schema);
        var errors = diagnostics.stream().filter(issue -> issue.severity() == BranchCoverageAnalyzer.Severity.ERROR).map(issue -> issue.code() + ":" + issue.gatewayId()).distinct().toList();
        return health.check(graph, schema, errors, diagnostics, MEMBERS);
    }
    private static <T> T only(List<T> values) { assertThat(values).hasSize(1); return values.get(0); }
    private static Graph chain(Node... reviews) {
        var nodes = new ArrayList<Node>(); nodes.add(node("start", NodeType.START)); nodes.addAll(Arrays.asList(reviews)); nodes.add(node("end", NodeType.END));
        var edges = new ArrayList<Edge>(); for (int index = 1; index < nodes.size(); index++) edges.add(edge("e" + index, nodes.get(index - 1).id(), nodes.get(index).id()));
        return new Graph(nodes, edges, 2);
    }
    /** 三条分支分别进入 x、y、z，再汇合结束。 */
    private static Graph branch(String first, String second) {
        return new Graph(List.of(node("start", NodeType.START), node("gate", NodeType.EXCLUSIVE_GATEWAY), review("x", "user:manager", Map.of()), review("y", "user:bob", Map.of()), review("z", "role:FINANCE", Map.of()), node("end", NodeType.END)),
                List.of(edge("s", "start", "gate"), new Edge("first", "gate", "x", first), new Edge("second", "gate", "y", second), new Edge("other", "gate", "z", "", true),
                        edge("xe", "x", "end"), edge("ye", "y", "end"), edge("ze", "z", "end")), 2);
    }
    private static Node node(String id, NodeType type) { return new Node(id, id, type, Map.of()); }
    private static Node review(String id, String rule, Map<String, String> extra) { var values = new HashMap<>(extra); values.put("assigneeRule", rule); return new Node(id, id, NodeType.USER_TASK, values); }
    private static Edge edge(String id, String source, String target) { return new Edge(id, source, target, ""); }
    private static FormSchema.Field number(String key, boolean required, Map<String, FieldVisibility> access) { return field(key, FormSchema.FieldType.NUMBER, required, null, access); }
    private static FormSchema.Field field(String key, FormSchema.FieldType type, boolean required, String visibleWhen, Map<String, FieldVisibility> access) {
        return new FormSchema.Field(key, key, type, required, null, null, null, null, null, null, null, null, access, visibleWhen, null);
    }
}
