package io.agentflow.approval.process;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.auth.AuthService;
import io.agentflow.common.Actor;
import io.agentflow.common.JsonUtil;
import io.agentflow.definition.DefinitionApplicationService;
import io.agentflow.form.FieldCalculation;
import io.agentflow.form.FieldVisibility;
import io.agentflow.form.FormSchema;
import io.agentflow.form.FormSchema.Field;
import io.agentflow.form.FormSchema.FieldType;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.flowable.engine.TaskService;
import org.flowable.task.api.Task;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import static io.agentflow.definition.DefinitionModels.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 审批人填写本节点字段、后续条件使用新值，以及修改记录按字段权限展示。
 * @author owlzhangfq@gmail.com
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:task-fields;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "agentflow.auth.demo-enabled=true"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class TaskFieldIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired AuthService auth;
    @Autowired JsonUtil json;
    @Autowired DefinitionApplicationService definitions;
    @Autowired TaskService tasks;
    @Autowired JdbcTemplate jdbc;

    @Test
    void filledAmountDrivesTheNextBranchAndKeepsTheSubmittedRound() throws Exception {
        String id = submit("user:finance", Map.of());
        Task first = task(id);
        var editable = get("/tasks/" + first.getId() + "/fields", "finance", 200);
        assertThat(editable.path("formSchema").path("fields").findValuesAsText("key")).containsExactly("approved", "secret");
        assertThat(editable.path("values")).isEmpty();
        fill(first, "finance", id, Map.of("claimed", "1"), 422, "TASK_FIELD_NOT_EDITABLE");
        assertThat(fill(first, "finance", id, Map.of("approved", "x"), 422, "FORM_VALIDATION_FAILED").path("details").path("fieldErrors").path("approved").asText())
                .isEqualTo("INVALID_NUMBER");
        fill(first, "bob", id, Map.of("approved", "80"), 403, "FORBIDDEN");
        fill(first, "finance", id, Map.of("approved", "5000", "secret", "内部说明"), 200, null);

        var detail = get("/applications/" + id, "employee", 200);
        assertThat(detail.path("payload").path("approved").asText()).isEqualTo("5000");
        assertThat(detail.path("payload").path("gap").asText()).isEqualTo("-4900");
        assertThat(detail.path("status").asText()).isEqualTo("IN_APPROVAL");
        assertThat(jdbc.queryForObject("SELECT payload_json FROM approval_submission_round WHERE application_id=?", String.class, id)).doesNotContain("approved");
        assertThat(jdbc.queryForObject("SELECT payload_json FROM audit_event WHERE application_id=? AND action='FILL_FIELDS'", String.class, id))
                .contains("修改了申请内容").doesNotContain("个字段", "内部说明", "5000");
        // 填写后任务仍待办理；批准时按新金额进入经理节点。
        assertThat(task(id).getId()).isEqualTo(first.getId());
        act(id, "finance", "APPROVE");
        assertThat(task(id).getTaskDefinitionKey()).isEqualTo("large");

        var own = get("/applications/" + id + "/field-changes", "employee", 200).path(0);
        assertThat(own.path("actor").asText()).isEqualTo("finance");
        assertThat(own.path("nodeName").asText()).isEqualTo("财务核定");
        assertThat(own.path("before").path("approved").isNull()).isTrue();
        assertThat(own.path("after").path("secret").asText()).isEqualTo("内部说明");
        var masked = get("/applications/" + id + "/field-changes", "manager", 200).path(0);
        assertThat(masked.path("after").path("secret").asText()).isEqualTo("已脱敏");
        assertThat(masked.path("after").path("approved").asText()).isEqualTo("5000");
        assertThat(get("/tasks/" + task(id).getId() + "/fields", "manager", 200).path("formSchema").path("fields")).isEmpty();
        assertThat(get("/applications/" + id + "/audit?action=FILL_FIELDS", "employee", 200).path("items")).hasSize(1);
    }

    @Test
    void staleVersionsAndRepeatedRequestsDoNotWriteTwice() throws Exception {
        String id = submit("user:finance", Map.of());
        Task task = task(id);
        long version = version(id);
        String key = UUID.randomUUID().toString();
        var body = Map.of("expectedVersion", version, "values", Map.of("approved", "80"));
        var first = post("/tasks/" + task.getId() + "/fields", "finance", key, body, 200);
        assertThat(post("/tasks/" + task.getId() + "/fields", "finance", key, body, 200)).isEqualTo(first);
        assertThat(version(id)).isEqualTo(version + 1);
        assertThat(post("/tasks/" + task.getId() + "/fields", "finance", UUID.randomUUID().toString(), body, 409).path("code").asText()).isEqualTo("CONCURRENCY_CONFLICT");
        fill(task, "finance", id, Map.of("approved", "80"), 422, "TASK_FIELD_CHANGE_CONFLICT");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM task_field_change WHERE application_id=?", Integer.class, id)).isEqualTo(1);
        act(id, "finance", "APPROVE");
        assertThat(application(id).path("status").asText()).isEqualTo("APPROVED");
    }

    @Test
    void conditionalFieldsAreFilledTogetherWithTheChangeThatNeedsThem() throws Exception {
        String id = submit("user:finance", Map.of(), conditionalSchema());
        Task task = task(id); long version = version(id);
        var initial = get("/tasks/" + task.getId() + "/fields", "finance", 200);
        assertThat(initial.path("conditional").asBoolean()).isTrue();
        assertThat(initial.path("formSchema").path("fields").findValuesAsText("key")).containsExactly("approved");

        var large = preview(task, "finance", version, Map.of("approved", "5000"), 200);
        assertThat(large.path("formSchema").path("fields").findValuesAsText("key")).containsExactly("approved", "reason");
        assertThat(large.path("values").path("approved").asText()).isEqualTo("5000");
        // 不下发条件，也不透露未授权字段。
        assertThat(large.toString()).doesNotContain("visibleWhen", "claimed", "remark");
        assertThat(preview(task, "finance", version, Map.of("approved", "1000"), 200).path("formSchema").path("fields").findValuesAsText("key")).containsExactly("approved");
        assertThat(preview(task, "finance", version, Map.of("claimed", "1"), 422).path("code").asText()).isEqualTo("TASK_FIELD_NOT_EDITABLE");
        preview(task, "bob", version, Map.of("approved", "5000"), 403);
        assertThat(version(id)).isEqualTo(version);
        assertThat(changes(id)).isZero();

        assertThat(fill(task, "finance", id, Map.of("approved", "5000"), 422, "FORM_VALIDATION_FAILED").path("details").path("fieldErrors").toString())
                .isEqualTo("{\"reason\":\"REQUIRED\"}");
        fill(task, "finance", id, Map.of("approved", "800", "reason", "说明"), 422, "TASK_FIELD_NOT_EDITABLE");
        fill(task, "finance", id, Map.of("approved", "5000", "reason", "合同调整"), 200, null);
        assertThat(version(id)).isEqualTo(version + 1);
        assertThat(changes(id)).isOne();
        assertThat(preview(task, "finance", version, Map.of("approved", "10"), 409).path("code").asText()).isEqualTo("CONCURRENCY_CONFLICT");
        assertThat(application(id).path("payload").path("reason").asText()).isEqualTo("合同调整");

        fill(task, "finance", id, Map.of("approved", "900"), 200, null);
        assertThat(application(id).path("payload").has("reason")).isFalse();
        var cleared = get("/applications/" + id + "/field-changes", "employee", 200).path(1);
        assertThat(cleared.path("before").path("reason").asText()).isEqualTo("合同调整");
        assertThat(cleared.path("after").path("reason").isNull()).isTrue();
        fill(task, "finance", id, Map.of("approved", "5000", "reason", "再次调整"), 200, null);
        act(id, "finance", "APPROVE");
        assertThat(task(id).getTaskDefinitionKey()).isEqualTo("large");
    }

    @Test
    void applicantStillSeesReviewerChangesAfterReturnAndWithdrawal() throws Exception {
        String returned = submit("user:finance", Map.of());
        fill(task(returned), "finance", returned, Map.of("approved", "80", "secret", "内部依据"), 200, null);
        act(returned, "finance", "RETURN");
        assertThat(application(returned).path("status").asText()).isEqualTo("RETURNED");

        String withdrawn = submit("user:finance", Map.of());
        fill(task(withdrawn), "finance", withdrawn, Map.of("approved", "80", "secret", "内部依据"), 200, null);
        post("/applications/" + withdrawn + "/withdraw", "employee", UUID.randomUUID().toString(), Map.of("expectedVersion", version(withdrawn), "comment", "补充材料"), 200);
        assertThat(application(withdrawn).path("status").asText()).isEqualTo("WITHDRAWN");

        for (String id : List.of(returned, withdrawn)) {
            var change = get("/applications/" + id + "/field-changes", "employee", 200);
            assertThat(change).hasSize(1);
            assertThat(change.at("/0/before/approved").isNull()).isTrue(); assertThat(change.at("/0/after/approved").asText()).isEqualTo("80");
            assertThat(change.at("/0/actor").asText()).isEqualTo("finance"); assertThat(change.at("/0/nodeName").asText()).isEqualTo("财务核定");
            assertThat(change.at("/0/roundNo").asInt()).isOne(); assertThat(change.at("/0/changedAt").asText()).isNotBlank();
        }
    }

    @Test
    void everySaveAndTheResubmittedContentRemainTraceable() throws Exception {
        String id = submit("user:finance", Map.of());
        fill(task(id), "finance", id, Map.of("approved", "80", "secret", "依据"), 200, null);
        var cleared = new HashMap<String, Object>(Map.of("approved", "60")); cleared.put("secret", null);
        fill(task(id), "finance", id, cleared, 200, null);
        act(id, "finance", "RETURN");
        var revised = mvc.perform(MockMvcRequestBuilders.put("/api/v1/applications/" + id).header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Authorization", "Bearer " + auth.login("demo", "employee", "demo").token()).contentType(MediaType.APPLICATION_JSON)
                .content(json.write(Map.of("expectedVersion", version(id), "title", "节点填写", "payload", Map.of("claimed", "90", "approved", "60"))))).andReturn().getResponse();
        assertThat(revised.getStatus()).as(revised.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        post("/applications/" + id + "/submit", "employee", UUID.randomUUID().toString(), Map.of("expectedVersion", version(id)), 200);
        fill(task(id), "finance", id, Map.of("approved", "70"), 200, null);

        var changes = get("/applications/" + id + "/field-changes", "employee", 200);
        assertThat(changes.findValuesAsText("roundNo")).containsExactly("1", "1", "2");
        assertThat(changes.findValuesAsText("nodeId")).containsOnly("review");
        assertThat(changes.at("/0/after/approved").asText()).isEqualTo("80"); assertThat(changes.at("/1/before/approved").asText()).isEqualTo("80");
        assertThat(changes.at("/1/after/approved").asText()).isEqualTo("60"); assertThat(changes.at("/1/after").has("secret")).isTrue(); assertThat(changes.at("/1/after/secret").isNull()).isTrue();
        // 自动计算的结果与办理人直接填写的内容分开标明。
        assertThat(changes.path(0).path("linkedFields")).extracting(JsonNode::asText).containsExactly("gap");
        assertThat(changes.at("/2/before/approved").asText()).isEqualTo("60"); assertThat(changes.at("/2/after/approved").asText()).isEqualTo("70");
        var rounds = get("/applications/" + id + "/rounds", "employee", 200);
        assertThat(rounds.findValues("payload")).extracting(value -> value.path("claimed").asText()).containsExactlyInAnyOrder("100", "90");
        assertThat(rounds.toString()).doesNotContain("\"80\"", "\"70\"");
    }

    @Test
    void savesThatTouchOnlyHiddenFieldsAreNotRevealed() throws Exception {
        String id = submit("user:finance", Map.of(), Map.of("review", FieldVisibility.EDITABLE, "large", FieldVisibility.HIDDEN), Map.of("review", FieldVisibility.EDITABLE));
        fill(task(id), "finance", id, Map.of("approved", "5000", "secret", "依据"), 200, null);
        fill(task(id), "finance", id, Map.of("secret", "补充依据"), 200, null);
        act(id, "finance", "APPROVE");
        assertThat(get("/applications/" + id + "/field-changes", "employee", 200)).hasSize(2);
        var shown = get("/applications/" + id + "/field-changes", "manager", 200);
        assertThat(shown).hasSize(1);
        assertThat(shown.toString()).doesNotContain("secret", "内部说明", "依据");
    }

    @Test
    void longHistoryReadsEachRoundOnlyOnce() throws Exception {
        String id = submit("user:finance", Map.of());
        fill(task(id), "finance", id, Map.of("approved", "5001"), 200, null);
        fill(task(id), "finance", id, Map.of("approved", "5002"), 200, null);
        for (String user : List.of("employee", "manager")) {
            if (user.equals("manager")) act(id, "finance", "APPROVE");
            long few = statements(id, user);
            for (int index = 0; index < 20; index++) copyLastChange(id);
            assertThat(statements(id, user)).as(user).isEqualTo(few);
        }
        assertThat(get("/applications/" + id + "/field-changes", "manager", 200)).hasSize(42);
    }

    @Test
    void legacyFieldCountsAreNotShownInTheTimeline() throws Exception {
        String id = submit("user:finance", Map.of());
        fill(task(id), "finance", id, Map.of("approved", "5000", "secret", "依据"), 200, null);
        jdbc.update("UPDATE audit_event SET payload_json=REPLACE(payload_json,'修改了申请内容','修改了 3 个字段') WHERE application_id=? AND action='FILL_FIELDS'", id);
        var event = get("/applications/" + id + "/audit?action=FILL_FIELDS", "employee", 200).path("items").path(0);
        assertThat(event.path("comment").asText()).isEqualTo("修改了申请内容");
    }

    @Test
    void countersignMembersCannotChangeContentAfterAnOpinion() throws Exception {
        String id = submit("role:FINANCE", Map.of("approvalMode", "ALL"));
        Task mine = assigned(id, "finance");
        fill(mine, "finance", id, Map.of("approved", "50"), 200, null);
        act(id, "finance", "APPROVE");
        Task other = assigned(id, "admin");
        assertThat(get("/tasks/" + other.getId() + "/fields", "admin", 200).path("formSchema").path("fields")).isEmpty();
        fill(other, "admin", id, Map.of("approved", "60"), 422, "TASK_FIELD_NOT_EDITABLE");
    }

    @Test
    void agreedContentStaysFrozenForAppendedApproversAndKeepsTheOriginalRoute() throws Exception {
        String id = submit("user:finance", Map.of());
        Task task = task(id);
        String key = UUID.randomUUID().toString();
        var body = Map.of("expectedVersion", version(id), "values", Map.of("approved", "5000"));
        var saved = post("/tasks/" + task.getId() + "/fields", "finance", key, body, 200);
        append(task, id, "finance", "alice");
        var before = application(id);
        assertThat(get("/tasks/" + task.getId() + "/fields", "alice", 200).path("formSchema").path("fields")).isEmpty();
        fill(task, "alice", id, Map.of("approved", "80"), 422, "TASK_FIELD_NOT_EDITABLE");
        // 原填写请求的回放只返回旧回执，不产生第二次修改。
        assertThat(post("/tasks/" + task.getId() + "/fields", "finance", key, body, 200)).isEqualTo(saved);
        assertUnchanged(id, before, task);
        act(id, "alice", "APPROVE");
        assertThat(application(id).path("status").asText()).isEqualTo("IN_APPROVAL");
        assertThat(task(id).getTaskDefinitionKey()).isEqualTo("large");
    }

    @Test
    void repeatedAppendAndTransferDoNotRestoreEditing() throws Exception {
        String id = submit("user:finance", Map.of());
        Task task = task(id);
        fill(task, "finance", id, Map.of("approved", "5000"), 200, null);
        append(task, id, "finance", "alice");
        append(task, id, "alice", "bob");
        var before = application(id);
        fill(task, "bob", id, Map.of("approved", "80"), 422, "TASK_FIELD_NOT_EDITABLE");
        assertUnchanged(id, before, task);
        post("/tasks/" + task.getId() + "/actions", "bob", UUID.randomUUID().toString(),
                Map.of("action", "TRANSFER", "targetUser", "admin", "expectedVersion", version(id)), 200);
        before = application(id);
        assertThat(get("/tasks/" + task.getId() + "/fields", "admin", 200).path("formSchema").path("fields")).isEmpty();
        fill(task, "admin", id, Map.of("approved", "80"), 422, "TASK_FIELD_NOT_EDITABLE");
        assertUnchanged(id, before, task);
        act(id, "admin", "APPROVE");
        assertThat(task(id).getTaskDefinitionKey()).isEqualTo("large");
    }

    @Test
    void nextNodeAndReopenedNodeCanStillBeFilledAfterEarlierApprovals() throws Exception {
        String id = submit("user:finance", Map.of(), Map.of("review", FieldVisibility.EDITABLE, "large", FieldVisibility.EDITABLE));
        Task first = task(id);
        fill(first, "finance", id, Map.of("approved", "5000"), 200, null);
        append(first, id, "finance", "alice");
        act(id, "alice", "APPROVE");
        Task large = task(id);
        // 上一节点有人同意不影响本节点正常填写。
        fill(large, "manager", id, Map.of("approved", "4000"), 200, null);
        post("/tasks/" + large.getId() + "/return-to-node", "manager", UUID.randomUUID().toString(),
                Map.of("targetNodeId", "review", "comment", "重新核定", "expectedVersion", version(id)), 200);
        Task reopened = task(id);
        assertThat(reopened.getTaskDefinitionKey()).isEqualTo("review");
        assertThat(reopened.getId()).isNotEqualTo(first.getId());
        fill(reopened, "finance", id, Map.of("approved", "80"), 200, null);
        act(id, "finance", "APPROVE");
        assertThat(application(id).path("status").asText()).isEqualTo("APPROVED");
    }

    @Test
    void concurrentFillAndAppendCannotBothApplyToTheSameVersion() throws Exception {
        String id = submit("user:finance", Map.of());
        Task task = task(id);
        long version = version(id);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        List<Integer> statuses;
        try {
            var fill = pool.submit(() -> { start.await(); return raw("/tasks/" + task.getId() + "/fields", Map.of("expectedVersion", version, "values", Map.of("approved", "80"))); });
            var append = pool.submit(() -> { start.await(); return raw("/tasks/" + task.getId() + "/additional-approver", Map.of("expectedVersion", version, "targetUser", "alice")); });
            start.countDown();
            statuses = List.of(fill.get(30, TimeUnit.SECONDS), append.get(30, TimeUnit.SECONDS));
        } finally { pool.shutdownNow(); }
        assertThat(statuses.stream().filter(value -> value == 200)).hasSize(1);
        assertThat(version(id)).isEqualTo(version + 1);
        assertThat(application(id).path("payload").has("approved")).isEqualTo(statuses.get(0) == 200);
        assertThat(changes(id)).isEqualTo(statuses.get(0) == 200 ? 1 : 0);
    }

    private static FormSchema conditionalSchema() {
        var editable = Map.of("review", FieldVisibility.EDITABLE);
        return new FormSchema(3, List.of(number("claimed", true, null, null), number("approved", false, editable, null),
                new Field("reason", "调整说明", FieldType.TEXT, true, null, null, null, null, null, null, null, null, editable, "approved > \"1000\"", null),
                new Field("remark", "备注", FieldType.TEXT, false, null, null, null, null, null, null, null, null, null, "approved > \"1000\"", null)));
    }
    private JsonNode preview(Task task, String user, long version, Map<String, Object> values, int status) throws Exception {
        return post("/tasks/" + task.getId() + "/fields/preview", user, UUID.randomUUID().toString(), Map.of("expectedVersion", version, "values", values), status);
    }
    private void append(Task task, String id, String user, String target) throws Exception {
        post("/tasks/" + task.getId() + "/additional-approver", user, UUID.randomUUID().toString(), Map.of("targetUser", target, "expectedVersion", version(id)), 200);
    }
    /** 金额、计算字段、版本、引擎条件变量和修改记录都不能被改写。 */
    private void assertUnchanged(String id, JsonNode before, Task task) throws Exception {
        var now = application(id);
        assertThat(now.path("version")).isEqualTo(before.path("version"));
        assertThat(now.path("payload")).isEqualTo(before.path("payload"));
        assertThat(((Map<?, ?>) tasks.getVariable(task.getId(), "formData")).get("approved")).hasToString("5000");
        assertThat(changes(id)).isEqualTo(1);
    }
    private void copyLastChange(String id) {
        jdbc.update("INSERT INTO task_field_change(id,tenant_id,application_id,round_no,application_version,task_id,node_id,node_name,actor_id,before_json,after_json,changed_at) "
                + "SELECT ?,tenant_id,application_id,round_no,application_version+1,task_id,node_id,node_name,actor_id,before_json,after_json,changed_at FROM task_field_change "
                + "WHERE application_id=? AND application_version=(SELECT MAX(application_version) FROM task_field_change WHERE application_id=?)", UUID.randomUUID().toString(), id, id);
    }
    private long statements(String id, String user) throws Exception {
        String token = auth.login("demo", user, "demo").token(); long before = STATEMENTS.get();
        mvc.perform(MockMvcRequestBuilders.get("/api/v1/applications/" + id + "/field-changes").header("Authorization", "Bearer " + token)).andExpect(status().isOk());
        return STATEMENTS.get() - before;
    }
    private int changes(String id) { return jdbc.queryForObject("SELECT COUNT(*) FROM task_field_change WHERE application_id=?", Integer.class, id); }
    private int raw(String path, Object body) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.post("/api/v1" + path).header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Authorization", "Bearer " + auth.login("demo", "finance", "demo").token()).contentType(MediaType.APPLICATION_JSON).content(json.write(body)))
                .andReturn().getResponse().getStatus();
    }

    private String submit(String rule, Map<String, String> extra) throws Exception { return submit(rule, extra, Map.of("review", FieldVisibility.EDITABLE)); }
    private String submit(String rule, Map<String, String> extra, Map<String, FieldVisibility> editable) throws Exception { return submit(rule, extra, editable, editable); }
    private String submit(String rule, Map<String, String> extra, Map<String, FieldVisibility> secret, Map<String, FieldVisibility> editable) throws Exception {
        var schema = new FormSchema(3, List.of(number("claimed", true, null, null), number("approved", false, editable, null),
                new Field("secret", "内部说明", FieldType.TEXT, false, null, null, null, null, null, null, null, true, secret),
                number("gap", false, null, new FieldCalculation(FieldCalculation.Operation.SUBTRACT, List.of("claimed", "approved"), null))));
        return submit(rule, extra, schema);
    }
    private String submit(String rule, Map<String, String> extra, FormSchema schema) throws Exception {
        var review = new HashMap<>(extra); review.put("assigneeRule", rule);
        var graph = new Graph(List.of(new Node("start", "开始", NodeType.START, Map.of()), new Node("review", "财务核定", NodeType.USER_TASK, review),
                new Node("gate", "金额判断", NodeType.EXCLUSIVE_GATEWAY, Map.of()), new Node("large", "大额审批", NodeType.USER_TASK, Map.of("assigneeRule", "user:manager")),
                new Node("end", "结束", NodeType.END, Map.of())),
                List.of(new Edge("e1", "start", "review", ""), new Edge("e2", "review", "gate", ""), new Edge("e3", "gate", "large", "approved > 1000"),
                        new Edge("e4", "gate", "end", "", true), new Edge("e5", "large", "end", "")));
        String key = "fields-" + UUID.randomUUID();
        var draft = definitions.create("demo", key, "节点填写", graph, schema);
        definitions.publish(new Actor("demo", "admin", Set.of("ADMIN")), draft.id(), draft.revision(), "发布");
        String id = post("/applications", "employee", UUID.randomUUID().toString(), Map.of("businessNo", UUID.randomUUID().toString(), "processKey", key,
                "definitionVersion", 1, "title", "节点填写", "payload", Map.of("claimed", "100")), 201).path("id").asText();
        post("/applications/" + id + "/submit", "employee", UUID.randomUUID().toString(), Map.of("expectedVersion", 1), 200);
        return id;
    }
    private static Field number(String key, boolean required, Map<String, FieldVisibility> access, FieldCalculation calculation) {
        return new Field(key, key, FieldType.NUMBER, required, null, null, null, null, null, null, null, null, access, null, calculation);
    }
    private JsonNode fill(Task task, String user, String id, Map<String, Object> values, int status, String code) throws Exception {
        var result = post("/tasks/" + task.getId() + "/fields", user, UUID.randomUUID().toString(), Map.of("expectedVersion", version(id), "values", values), status);
        if (code != null) assertThat(result.path("code").asText()).isEqualTo(code);
        return result;
    }
    private void act(String id, String user, String action) throws Exception {
        Task task = all(id).stream().filter(item -> user.equals(item.getAssignee())).findFirst().orElseGet(() -> all(id).get(0));
        post("/tasks/" + task.getId() + "/actions", user, UUID.randomUUID().toString(), Map.of("action", action, "comment", "意见", "expectedVersion", version(id)), 200);
    }
    private List<Task> all(String id) { return tasks.createTaskQuery().processVariableValueEquals("applicationId", id).orderByTaskAssignee().asc().list(); }
    private Task task(String id) { assertThat(all(id)).hasSize(1); return all(id).get(0); }
    private Task assigned(String id, String user) { return all(id).stream().filter(item -> user.equals(item.getAssignee())).findFirst().orElseThrow(); }
    private JsonNode application(String id) throws Exception { return get("/applications/" + id, "employee", 200); }
    private long version(String id) throws Exception { return application(id).path("version").asLong(); }
    private JsonNode post(String path, String user, String key, Object body, int status) throws Exception {
        return json.read(mvc.perform(MockMvcRequestBuilders.post("/api/v1" + path).header("Idempotency-Key", key)
                .header("Authorization", "Bearer " + auth.login("demo", user, "demo").token()).contentType(MediaType.APPLICATION_JSON).content(json.write(body)))
                .andExpect(status().is(status)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }
    private JsonNode get(String path, String user, int status) throws Exception {
        return json.read(mvc.perform(MockMvcRequestBuilders.get("/api/v1" + path).header("Authorization", "Bearer " + auth.login("demo", user, "demo").token()))
                .andExpect(status().is(status)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }

    private static final AtomicLong STATEMENTS = new AtomicLong();

    /**
     * 统计本用例数据源准备的语句数，包含业务映射和引擎查询。
     * @author owlzhangfq@gmail.com
     */
    @TestConfiguration
    static class StatementCounting {
        @Bean static BeanPostProcessor countingDataSource() {
            return new BeanPostProcessor() {
                @Override public Object postProcessAfterInitialization(Object bean, String name) {
                    return bean instanceof DataSource source ? new DelegatingDataSource(source) {
                        @Override public Connection getConnection() throws SQLException { return counting(super.getConnection()); }
                    } : bean;
                }
            };
        }
        private static Connection counting(Connection target) {
            return (Connection) Proxy.newProxyInstance(StatementCounting.class.getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, arguments) -> {
                if (method.getName().equals("prepareStatement")) STATEMENTS.incrementAndGet();
                try { return method.invoke(target, arguments); } catch (InvocationTargetException failure) { throw failure.getCause(); }
            });
        }
    }
}
