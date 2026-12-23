package io.agentflow.approval.operations;

import static io.agentflow.definition.DefinitionModels.*;
import static io.agentflow.support.MutationRequests.post;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentflow.auth.AuthService;
import io.agentflow.common.Actor;
import io.agentflow.common.JsonUtil;
import io.agentflow.definition.DefinitionApplicationService;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flowable.engine.TaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 用已知起止时间核对节点耗时、会签、退回重进、终止与缺失的口径，以及积压与归档前后的一致性。
 * @author owlzhangfq@gmail.com
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${AGENTFLOW_OPERATIONS_TEST_URL:jdbc:h2:mem:approval-efficiency;DB_CLOSE_DELAY=-1}",
        "spring.datasource.username=${AGENTFLOW_OPERATIONS_TEST_USER:sa}",
        "spring.datasource.password=${AGENTFLOW_OPERATIONS_TEST_PASSWORD:}",
        "spring.datasource.driver-class-name=${AGENTFLOW_OPERATIONS_TEST_DRIVER:org.h2.Driver}",
        "agentflow.auth.demo-enabled=true"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ApprovalEfficiencyIntegrationTest {
    private static final Instant DAY = Instant.parse("2020-01-02T00:00:00Z");
    @Autowired MockMvc mvc;
    @Autowired AuthService auth;
    @Autowired JsonUtil json;
    @Autowired JdbcTemplate jdbc;
    @Autowired TaskService tasks;
    @Autowired DefinitionApplicationService definitions;
    @Autowired AuditRetentionService retention;
    @Autowired org.flowable.spring.SpringProcessEngineConfiguration engine;
    private final String key = "efficiency-" + UUID.randomUUID();
    private boolean published;

    @AfterEach
    void resetClock() { engine.getClock().reset(); }

    @Test
    void percentilesUseRealSamplesAndEveryOtherResultIsCountedSeparately() throws Exception {
        for (int minutes = 1; minutes <= 10; minutes++) {
            String app = round("demo", UUID.randomUUID().toString(), 1, "APPROVED", minutes);
            task(app, 1, "review", 0, minutes, "APPROVE", null);
        }
        task(round("demo", UUID.randomUUID().toString(), 1, "WITHDRAWN", 30), 1, "review", 0, 30, null, "填错了");
        task(round("demo", UUID.randomUUID().toString(), 1, "APPROVED", 30), 1, "review", 0, 30, null, null);
        task(round("demo", UUID.randomUUID().toString(), 1, "APPROVED", -5), 1, "review", 30, 10, "APPROVE", null);
        task(round("demo", UUID.randomUUID().toString(), 1, "IN_APPROVAL", null), 1, "review", 0, null, null, null);
        round("demo", UUID.randomUUID().toString(), 1, "RETURNED", 5, false);
        var report = report("");
        var total = report.path("total");
        assertThat(numbers(total, "rounds", "samples", "returned", "rejected", "terminated", "inApproval", "invalidTiming")).containsExactly(15L, 11L, 1L, 0L, 1L, 1L, 1L);
        // 11 个样本为 1 至 10 分钟和 30 分钟，按最近秩取第 6 个和第 10 个。
        assertThat(numbers(total, "p50Seconds", "p90Seconds")).containsExactly(360L, 600L);
        var node = report.path("nodes").get(0);
        assertThat(numbers(node, "visits", "samples", "unfinished", "terminated", "unrecorded", "invalidTiming", "repeatVisits")).containsExactly(14L, 10L, 1L, 1L, 1L, 1L, 0L);
        assertThat(numbers(node, "p50Seconds", "p90Seconds")).containsExactly(300L, 540L);
        assertThat(report.path("unverifiedRounds").asLong()).isOne();
    }

    @Test
    void countersignUsesNodeStartAndEndInsteadOfAddingMembers() throws Exception {
        String approved = round("demo", UUID.randomUUID().toString(), 1, "APPROVED", 20);
        task(approved, 1, "review", 0, 5, "APPROVE", null); task(approved, 1, "review", 0, 20, "APPROVE", null);
        // 加签成员在办理期间加入，减签成员没有结论，都不改变这次办理的起止。
        task(approved, 1, "review", 3, 12, "APPROVE", null); task(approved, 1, "review", 0, 2, null, "Delete MI execution");
        String threshold = round("demo", UUID.randomUUID().toString(), 1, "APPROVED", 8);
        task(threshold, 1, "review", 0, 8, "APPROVE", null); task(threshold, 1, "review", 0, 8, null, "MI_END");
        String rejected = round("demo", UUID.randomUUID().toString(), 1, "REJECTED", 6);
        task(rejected, 1, "review", 0, 6, "REJECT", null); task(rejected, 1, "review", 0, 6, null, "REJECT by finance");
        String withdrawn = round("demo", UUID.randomUUID().toString(), 1, "WITHDRAWN", 9);
        task(withdrawn, 1, "review", 0, 4, "APPROVE", null); task(withdrawn, 1, "review", 0, 9, null, "不再需要");
        var node = report("").path("nodes").get(0);
        assertThat(numbers(node, "visits", "samples", "terminated", "p50Seconds", "p90Seconds")).containsExactly(4L, 3L, 1L, 480L, 1200L);
    }

    @Test
    void returningToANodeCountsAnotherVisitWithItsOwnDuration() throws Exception {
        String app = round("demo", UUID.randomUUID().toString(), 1, "RETURNED", 40);
        task(app, 1, "first", 0, 10, "APPROVE", null); task(app, 1, "second", 10, 15, "RETURN_TO_NODE", "Change activity to first");
        task(app, 1, "first", 15, 35, "APPROVE", null); task(app, 1, "second", 35, 40, "RETURN", null);
        round("demo", app, 2, "APPROVED", 60); task(app, 2, "first", 0, 30, "APPROVE", null); task(app, 2, "second", 30, 60, "APPROVE", null);
        var report = report("");
        var first = node(report, "first"); var second = node(report, "second");
        assertThat(numbers(first, "visits", "applications", "repeatVisits", "samples", "p50Seconds", "p90Seconds")).containsExactly(3L, 1L, 2L, 3L, 1200L, 1800L);
        assertThat(numbers(second, "visits", "applications", "repeatVisits", "samples", "p50Seconds", "p90Seconds")).containsExactly(3L, 1L, 2L, 3L, 300L, 1800L);
        assertThat(report.path("roundNumbers").findValuesAsText("roundNo")).containsExactly("1", "2");
        assertThat(report.path("roundNumbers").get(1).path("span").path("p50Seconds").asLong()).isEqualTo(3600);
        assertThat(report.path("roundNumbers").get(0).path("span").has("p50Seconds")).isFalse();
    }

    @Test
    void organizationsUseTheNamesFrozenAtSubmissionAndKeepUnknownExplicit() throws Exception {
        organization(round("demo", UUID.randomUUID().toString(), 1, "APPROVED", 10), "研发%部");
        organization(round("demo", UUID.randomUUID().toString(), 1, "APPROVED", 30), "研发%部");
        round("demo", UUID.randomUUID().toString(), 1, "APPROVED", 5);
        round("other", UUID.randomUUID().toString(), 1, "APPROVED", 5);
        var report = report("");
        assertThat(report.path("organizations").size()).isEqualTo(2);
        assertThat(report.path("organizations").get(0).path("departmentName").asText()).isEqualTo("研发%部");
        assertThat(numbers(report.path("organizations").get(0).path("span"), "rounds", "p50Seconds", "p90Seconds")).containsExactly(2L, 600L, 1800L);
        assertThat(report.path("organizations").get(1).has("departmentName")).isFalse();
        assertThat(report("发%").path("total").path("rounds").asLong()).isEqualTo(2);
        assertThat(report.path("versions").get(0).path("span")).isEqualTo(report.path("total"));
    }

    @Test
    void archivingAuditEventsDoesNotChangeTheReport() throws Exception {
        String app = round("demo", UUID.randomUUID().toString(), 1, "APPROVED", 20);
        task(app, 1, "review", 0, 5, "APPROVE", null); task(app, 1, "review", 0, 20, "APPROVE", null);
        var before = (ObjectNode) report("");
        assertThat(retention.runForTenant(new Actor("demo", "admin", Set.of("ADMIN")), 365).archivedCount()).isGreaterThanOrEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_event WHERE application_id=?", Long.class, app)).isZero();
        var after = (ObjectNode) report("");
        before.remove("generatedAt"); after.remove("generatedAt");
        assertThat(after).isEqualTo(before);
        assertThat(after.path("nodes").get(0).path("samples").asLong()).isOne();
    }

    @Test
    void backlogIgnoresTheSubmissionWindowAndCountsACountersignOnce() throws Exception {
        String old = submit("old"), recent = submit("recent"), paused = submit("paused");
        started(old, 7200); started(recent, 600);
        control(paused, "pause");
        var finished = tasks.createTaskQuery().processVariableValueEquals("applicationId", old).taskAssignee("finance").singleResult();
        action(old, finished.getId());
        var report = report("");
        assertThat(report.path("total").path("rounds").asLong()).as("window is years before the submissions").isZero();
        var backlog = report.path("backlog");
        assertThat(numbers(backlog, "approvals", "tasks", "pausedApprovals")).containsExactly(2L, 3L, 1L);
        var operations = json.read(mvc.perform(get("/api/v1/operations/approvals").param("processKey", key).header("Authorization", token("admin")))
                .andReturn().getResponse().getContentAsString(), JsonNode.class);
        assertThat(operations.path("pendingTasks").asLong()).as("same backlog as the operations report").isEqualTo(3);
        var node = backlog.path("nodes").get(0);
        assertThat(node.path("nodeId").asText()).isEqualTo("review");
        assertThat(node.path("p50Seconds").asLong()).isBetween(600L, 660L); assertThat(node.path("oldestSeconds").asLong()).isBetween(7200L, 7260L);
        var page = read("/waiting?processKey=" + key + "&definitionVersion=1&nodeId=review", "admin", 200);
        assertThat(page.path("items").findValuesAsText("applicationId")).containsExactly(old, recent);
        assertThat(page.path("items").findValuesAsText("openTasks")).containsExactly("1", "2");
        var last = page.path("items").get(0);
        var next = read("/waiting?processKey=" + key + "&definitionVersion=1&nodeId=review&afterStartedAt=" + last.path("startedAt").asText() + "&afterId=" + old, "admin", 200);
        assertThat(next.path("items").findValuesAsText("applicationId")).containsExactly(recent);
        assertThat(next.path("more").asBoolean()).isFalse();
    }

    @Test
    void onlyAdministratorsMayReadAndInvalidPositionsAreRejected() throws Exception {
        read("?processKey=" + key, "alice", 403); read("/waiting?processKey=" + key + "&definitionVersion=1&nodeId=review", "finance", 403);
        for (String query : List.of("?unknown=1", "/waiting", "/waiting?processKey=a&definitionVersion=0&nodeId=b", "/waiting?processKey=a&definitionVersion=1&nodeId=b&afterId=" + UUID.randomUUID(),
                "/waiting?processKey=a&definitionVersion=1&nodeId=b&afterId=x&afterStartedAt=2020-01-01T00:00:00Z")) assertThat(read(query, "admin", 400).path("code").asText()).isEqualTo("INVALID_OPERATIONS_QUERY");
    }

    private String submit(String name) throws Exception {
        if (!published) {
            published = true;
            var graph = new Graph(List.of(new Node("start", "开始", NodeType.START, Map.of()), new Node("review", "财务会签", NodeType.USER_TASK, Map.of("assigneeRule", "role:FINANCE", "approvalMode", "ALL")),
                    new Node("end", "结束", NodeType.END, Map.of())), List.of(new Edge("a", "start", "review", ""), new Edge("b", "review", "end", "")));
            definitions.publish(new Actor("demo", "admin", Set.of("ADMIN")), definitions.create("demo", key, "耗时统计", graph).id(), 0, "耗时统计验收");
        }
        String app = send("/api/v1/applications", "alice", Map.of("processKey", key, "definitionVersion", 1, "businessNo", key + name, "title", name, "payload", Map.of()), 201).path("id").asText();
        send("/api/v1/applications/" + app + "/submit", "alice", Map.of("expectedVersion", 1), 200); return app;
    }
    private void started(String app, long secondsAgo) {
        jdbc.update("UPDATE ACT_HI_TASKINST SET START_TIME_=? WHERE PROC_INST_ID_=(SELECT process_instance_id FROM approval_submission_round WHERE application_id=?)", Timestamp.from(Instant.now().minusSeconds(secondsAgo)), app);
    }
    private void action(String app, String task) throws Exception { send("/api/v1/tasks/" + task + "/actions", "finance", Map.of("expectedVersion", version(app), "action", "APPROVE", "comment", "统计验证"), 200); }
    private void control(String app, String action) throws Exception { send("/api/v1/applications/" + app + "/rounds/1/runtime/" + action, "admin", Map.of("expectedVersion", version(app), "reason", "统计验证"), 200); }
    private long version(String app) { return jdbc.queryForObject("SELECT version FROM approval_application WHERE id=?", Long.class, app); }

    private String round(String tenant, String app, int number, String state, Integer minutes) { return round(tenant, app, number, state, minutes, true); }
    /** 负数分钟表示完成早于提交；bound 为 false 时没有可核对的流程历史。 */
    private String round(String tenant, String app, int number, String state, Integer minutes, boolean bound) {
        if (number == 1) jdbc.update("INSERT INTO approval_application(id,tenant_id,business_no,process_key,definition_version,created_by,title,payload_json,status,round_no,version) VALUES(?,?,?,?,1,'alice','耗时样例','{}','APPROVED',1,5)", app, tenant, app, key);
        String instance = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO approval_submission_round(tenant_id,application_id,round_no,process_instance_id,definition_version,title,payload_json,submitted_by,submitted_at,status,completed_by,completed_at) VALUES(?,?,?,?,1,'耗时样例','{}','alice',?,?,?,?)",
                tenant, app, number, instance, at(0), state, minutes == null ? null : "finance", minutes == null ? null : at(minutes));
        if (bound) {
            for (var entry : Map.of("tenantId", tenant, "applicationId", app).entrySet()) jdbc.update("INSERT INTO ACT_HI_VARINST(ID_,PROC_INST_ID_,EXECUTION_ID_,NAME_,VAR_TYPE_,TEXT_) VALUES(?,?,?,?,'string',?)", UUID.randomUUID().toString(), instance, instance, entry.getKey(), entry.getValue());
            jdbc.update("INSERT INTO ACT_HI_VARINST(ID_,PROC_INST_ID_,EXECUTION_ID_,NAME_,VAR_TYPE_,LONG_) VALUES(?,?,?,'roundNo','integer',?)", UUID.randomUUID().toString(), instance, instance, number);
        }
        return app;
    }
    private void task(String app, int round, String node, int from, Integer to, String decision, String reason) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO ACT_HI_TASKINST(ID_,PROC_INST_ID_,TASK_DEF_KEY_,NAME_,TENANT_ID_,START_TIME_,END_TIME_,DELETE_REASON_) VALUES(?,(SELECT process_instance_id FROM approval_submission_round WHERE application_id=? AND round_no=?),?,?,'demo',?,?,?)",
                id, app, round, node, "节点 " + node, Timestamp.from(at(from).toInstant()), to == null ? null : Timestamp.from(at(to).toInstant()), reason);
        if (decision != null) jdbc.update("INSERT INTO audit_event(id,tenant_id,event_id,aggregate_type,aggregate_id,aggregate_version,application_id,action,actor_id,payload_json,occurred_at) VALUES(?,'demo',?,'Task',?,1,?,?,'finance','{}',?)",
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), id, app, decision, at(to));
    }
    private void organization(String app, String department) { jdbc.update("UPDATE approval_submission_round SET initiator_context_json='{}',initiator_legal_entity_name='总部',initiator_department_name=?,initiator_position_name='专员' WHERE application_id=?", department, app); }
    private static OffsetDateTime at(int minutes) { return DAY.plusSeconds(minutes * 60L).atOffset(java.time.ZoneOffset.UTC); }

    private static List<Long> numbers(JsonNode value, String... fields) { return java.util.Arrays.stream(fields).map(field -> value.path(field).asLong(-1)).toList(); }
    private static JsonNode node(JsonNode report, String id) {
        for (var node : report.path("nodes")) if (id.equals(node.path("nodeId").asText())) return node;
        throw new AssertionError(id);
    }
    private JsonNode report(String organization) throws Exception {
        return json.read(mvc.perform(get("/api/v1/operations/approval-efficiency").param("from", "2020-01-01").param("to", "2020-01-03").param("processKey", key).param("organization", organization)
                .header("Authorization", token("admin"))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }
    private JsonNode read(String path, String user, int expected) throws Exception {
        var response = mvc.perform(get("/api/v1/operations/approval-efficiency" + path).header("Authorization", token(user))).andReturn().getResponse();
        assertThat(response.getStatus()).as(path + response.getContentAsString()).isEqualTo(expected); return json.read(response.getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }
    private JsonNode send(String path, String user, Object body, int expected) throws Exception {
        var response = mvc.perform(post(path).header("Authorization", token(user)).contentType(MediaType.APPLICATION_JSON).content(json.write(body))).andReturn().getResponse();
        assertThat(response.getStatus()).as(path + response.getContentAsString()).isEqualTo(expected); return json.read(response.getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }
    private String token(String user) { return "Bearer " + auth.login("demo", user, "demo").token(); }
}
