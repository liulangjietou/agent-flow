package io.agentflow.definition;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.auth.AuthService;
import io.agentflow.common.Actor;
import io.agentflow.common.JsonUtil;
import io.agentflow.form.FormSchema;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import static io.agentflow.definition.DefinitionModels.*;
import static io.agentflow.support.MutationRequests.post;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 预检与发布使用同一结论：预检说能阻断的，直接调用发布接口同样被拒绝。
 * @author owlzhangfq@gmail.com
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:definition-health;DB_CLOSE_DELAY=-1", "agentflow.auth.demo-enabled=true"})
@AutoConfigureMockMvc
class DefinitionHealthIntegrationTest {
    private static final Actor ADMIN = new Actor("demo", "admin", Set.of("ADMIN"));
    @Autowired MockMvc mvc;
    @Autowired AuthService auth;
    @Autowired JsonUtil json;
    @Autowired DefinitionApplicationService definitions;
    @Autowired JdbcTemplate jdbc;

    @Test
    void everyBlockingItemAlsoStopsADirectPublishCallAndNothingElseDoes() throws Exception {
        var schema = new FormSchema(3, List.of(amount(true)));
        var samples = new HashMap<String, Graph>();
        samples.put("ASSIGNEE_NOT_AVAILABLE", chain(review("a", "user:nobody", Map.of())));
        samples.put("APPROVAL_PATH_REQUIRED", branch("amount > 1000", "end"));
        samples.put("BRANCH_COVERAGE_GAP", withoutDefault(branch("amount > 1000", "b"), "amount < 1000"));
        for (var sample : samples.entrySet()) {
            var result = validate(sample.getValue(), schema, "admin");
            assertThat(rules(result, "BLOCKING")).as(sample.getKey()).containsExactly(sample.getKey());
            assertThat(publish(sample.getValue(), schema, 422)).isEqualTo("DRAFT");
        }
        // 警告和待验证项只提醒，设计者确认后可以发布。
        var conflict = chain(review("a", "user:manager", Map.of()), review("b", "user:manager", Map.of("differentApproverFrom", "a")));
        assertThat(rules(validate(conflict, null, "admin"), "WARNING")).containsExactly("APPROVER_ALWAYS_EXCLUDED");
        assertThat(publish(conflict, null, 200)).isEqualTo("PUBLISHED");
    }

    @Test
    void blockingFindingsAndLegacyErrorsDescribeTheSameProblems() throws Exception {
        var graph = withoutDefault(branch("amount > 1000", "end"), "amount < 1000");
        var result = validate(graph, new FormSchema(3, List.of(amount(true))), "admin");
        var errors = new ArrayList<String>(); result.path("errors").forEach(value -> errors.add(value.asText().split(":")[0]));
        assertThat(rules(result, "BLOCKING")).containsExactlyInAnyOrderElementsOf(errors);
        var gap = result.path("findings").get(1);
        assertThat(gap.path("targetId").asText()).isEqualTo("gate"); assertThat(gap.path("fieldKey").asText()).isEqualTo("amount");
        assertThat(gap.path("sampleValue").asText()).isEqualTo("1000");
    }

    @Test
    void theEqualValueShowsWhichBranchItActuallyTakesAndSimulationAgrees() throws Exception {
        var schema = new FormSchema(3, List.of(amount(true))); var graph = branch("amount > 1000", "b");
        var result = validate(graph, schema, "admin");
        assertThat(result.path("findings")).isEmpty();
        for (var sample : result.path("branchSamples")) {
            var simulated = definitions.simulatePreview("demo", graph, schema, new EvaluationContext(Map.of("amount", sample.path("value").asText()), schema.fieldTypes()));
            String target = graph.edges().stream().filter(edge -> edge.id().equals(sample.path("edgeId").asText())).findFirst().orElseThrow().target();
            assertThat(simulated.path()).as(sample.toString()).contains(target);
        }
        assertThat(result.path("branchSamples").get(1).path("value").asText()).isEqualTo("1000");
        assertThat(result.path("branchSamples").get(1).path("edgeId").asText()).isEqualTo("other");
        // 原字段不变，旧客户端继续可用。
        assertThat(result.has("errors")).isTrue(); assertThat(result.has("branchDiagnostics")).isTrue();
    }

    @Test
    void checkingChangesNothingAndOrdinaryUsersLearnNothingAboutPeople() throws Exception {
        var conflict = chain(review("a", "user:manager", Map.of()), review("b", "user:manager", Map.of("differentApproverFrom", "a")));
        String before = counts();
        validate(conflict, null, "admin");
        assertThat(counts()).isEqualTo(before);
        var limited = validate(conflict, null, "employee");
        assertThat(limited.path("findings")).isEmpty(); assertThat(limited.path("errors")).isEmpty();
        assertThat(validate(chain(review("a", "user:nobody", Map.of())), null, "employee").path("findings")).isEmpty();
    }

    private String counts() {
        return List.of("approval_definition", "approval_application", "audit_event", "ACT_RU_EXECUTION", "ACT_RE_PROCDEF").stream()
                .map(table -> table + jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Long.class)).toList().toString();
    }
    private String publish(Graph graph, FormSchema schema, int expected) throws Exception {
        var draft = definitions.create("demo", "health-" + UUID.randomUUID(), "体检", graph, schema);
        mvc.perform(post("/api/v1/process-definitions/" + draft.id() + "/publish?expectedRevision=0").header("Authorization", token("admin"))
                .contentType(MediaType.APPLICATION_JSON).content("{\"changeNote\":\"直接发布\"}")).andExpect(status().is(expected));
        return definitions.get("demo", draft.id()).status().name();
    }
    private JsonNode validate(Graph graph, FormSchema schema, String user) throws Exception {
        var body = new HashMap<String, Object>(); body.put("graph", graph); body.put("formSchema", schema);
        return json.read(mvc.perform(post("/api/v1/process-definitions/validate").header("Authorization", token(user)).contentType(MediaType.APPLICATION_JSON).content(json.write(body)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }
    private String token(String user) { return "Bearer " + auth.login("demo", user, "demo").token(); }
    private static List<String> rules(JsonNode result, String level) {
        var rules = new ArrayList<String>(); result.path("findings").forEach(item -> { if (item.path("level").asText().equals(level)) rules.add(item.path("rule").asText()); }); return rules;
    }
    private static FormSchema.Field amount(boolean required) { return new FormSchema.Field("amount", "金额", FormSchema.FieldType.NUMBER, required, null, null, null, null, null); }
    private static Node review(String id, String rule, Map<String, String> extra) { var values = new HashMap<>(extra); values.put("assigneeRule", rule); return new Node(id, id, NodeType.USER_TASK, values); }
    private static Graph chain(Node... reviews) {
        var nodes = new ArrayList<Node>(); nodes.add(new Node("start", "开始", NodeType.START, Map.of())); nodes.addAll(List.of(reviews)); nodes.add(new Node("end", "结束", NodeType.END, Map.of()));
        var edges = new ArrayList<Edge>(); for (int index = 1; index < nodes.size(); index++) edges.add(new Edge("e" + index, nodes.get(index - 1).id(), nodes.get(index).id(), ""));
        return new Graph(nodes, edges, 2);
    }
    private static Graph branch(String condition, String defaultTarget) {
        return new Graph(List.of(new Node("start", "开始", NodeType.START, Map.of()), new Node("gate", "金额", NodeType.EXCLUSIVE_GATEWAY, Map.of()), review("a", "user:manager", Map.of()),
                review("b", "role:FINANCE", Map.of()), new Node("end", "结束", NodeType.END, Map.of())), List.of(new Edge("s", "start", "gate", ""), new Edge("large", "gate", "a", condition),
                new Edge("other", "gate", defaultTarget, "", true), new Edge("ab", "a", "b", ""), new Edge("be", "b", "end", "")), 2);
    }
    private static Graph withoutDefault(Graph graph, String condition) {
        return new Graph(graph.nodes(), graph.edges().stream().map(edge -> edge.defaultBranch() ? new Edge(edge.id(), edge.source(), edge.target(), condition) : edge).toList(), 2);
    }
}
