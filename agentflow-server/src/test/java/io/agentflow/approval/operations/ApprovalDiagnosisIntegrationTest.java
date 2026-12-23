package io.agentflow.approval.operations;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.auth.AuthService;
import io.agentflow.common.Actor;
import io.agentflow.common.JsonUtil;
import io.agentflow.definition.DefinitionApplicationService;
import io.agentflow.definition.SubprocessPolicy;
import io.agentflow.organization.LocalOrganizationDirectory;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.flowable.task.api.Task;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import static io.agentflow.definition.DefinitionModels.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 跨申请诊断：检出、处置、复查的完整过程，以及正常等待、越权与分页对照。
 * @author owlzhangfq@gmail.com
 */
@SpringBootTest(properties = {"spring.datasource.url=${AGENTFLOW_DIAGNOSIS_URL:jdbc:h2:mem:approval-diagnosis;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000}",
        "spring.datasource.driver-class-name=${AGENTFLOW_DIAGNOSIS_DRIVER:org.h2.Driver}", "spring.datasource.username=${AGENTFLOW_DIAGNOSIS_USER:sa}",
        "spring.datasource.password=${AGENTFLOW_DIAGNOSIS_PASSWORD:}", "agentflow.auth.demo-enabled=true"})
@AutoConfigureMockMvc
class ApprovalDiagnosisIntegrationTest {
    private static final String PATH = "/api/v1/operations/approval-diagnoses";
    @Autowired MockMvc mvc;
    @MockitoSpyBean AuthService auth;
    @Autowired JsonUtil json;
    @Autowired DefinitionApplicationService definitions;
    @Autowired TaskService tasks;
    @Autowired RuntimeService runtime;
    @Autowired JdbcTemplate jdbc;
    @MockitoSpyBean LocalOrganizationDirectory directory;

    @Test
    void aTaskLeftWithoutAnyApproverIsFoundReassignedAndThenLeavesTheList() throws Exception {
        String key = publish(Map.of("assigneeRule", "user:manager"));
        String healthy = submit(key, "alice"), inactive = submit(key, "alice"), legacy = submit(key, "alice");
        Task task = task(inactive);
        tasks.setAssignee(task(legacy).getId(), null);
        assertThat(list(key, "")).extracting(this::application).containsExactly(legacy);
        assertThat(list(key, "").get(0).path("reason").asText()).isEqualTo("NO_CANDIDATE");

        tasks.setAssignee(task.getId(), "cashier");
        long version = version(inactive); int audits = audits(inactive);
        var item = only(list(key, "&kind=NO_APPROVER"), inactive);
        assertThat(item.path("kind").asText()).isEqualTo("NO_APPROVER");
        assertThat(item.path("reason").asText()).isEqualTo("ASSIGNEE_INELIGIBLE");
        assertThat(item.path("assignee").asText()).isEqualTo("cashier");
        assertThat(item.path("approverCount").asInt()).isZero();
        assertThat(item.path("taskId").asText()).isEqualTo(task.getId());
        assertThat(item.path("nodeName").asText()).isEqualTo("人工审批");
        assertThat(item.path("roundNo").asInt()).isOne();
        assertThat(texts(item.path("actions"))).containsExactly("REASSIGN");
        // 查询本身不产生版本、审计或任务变化。
        assertThat(version(inactive)).isEqualTo(version); assertThat(audits(inactive)).isEqualTo(audits);

        send("/api/v1/applications/" + inactive + "/rounds/1/runtime/tasks/" + task.getId() + "/reassign", "admin",
                Map.of("targetUser", "bob", "reason", "原审批人已离职", "expectedVersion", version), 200);
        assertThat(list(key, "")).extracting(this::application).containsExactly(legacy);
        assertThat(list(key, "&applicationId=" + inactive)).isEmpty();
        assertThat(list(key, "&applicationId=" + healthy)).isEmpty();
    }

    @Test
    void anEmptyRoleIsReportedButAnEmptyReassignmentListIsNot() throws Exception {
        String key = publish(Map.of("assigneeRule", "role:FINANCE")); String app = submit(key, "alice");
        assertThat(list(key, "")).isEmpty();
        // 只剩当前管理员能办：没有其他改派目标，但待办仍有人处理。
        remainOnly("admin");
        assertThat(read("/api/v1/applications/" + app + "/rounds/1/runtime/tasks/" + task(app).getId() + "/targets", "admin", 200)).isEmpty();
        assertThat(list(key, "")).isEmpty();
        remainOnly("bob");
        assertThat(only(list(key, ""), app).path("reason").asText()).isEqualTo("CANDIDATES_INELIGIBLE");
    }

    @Test
    void anUnresolvableDirectoryIsNeverPresentedAsNobody() throws Exception {
        String key = publish(Map.of("assigneeRule", "role:FINANCE")); String app = submit(key, "alice");
        remainOnly();
        doReturn(false).when(directory).resolvable(anyString(), any());
        var item = only(list(key, ""), app);
        assertThat(item.path("kind").asText()).isEqualTo("UNVERIFIED");
        assertThat(item.path("reason").asText()).isEqualTo("DIRECTORY_UNRESOLVED");
        assertThat(list(key, "&kind=NO_APPROVER")).isEmpty();
    }

    @Test
    void onlyTheApplicantMayUrgeAnOverdueTaskAndTheCooldownIsShown() throws Exception {
        String key = publish(Map.of("assigneeRule", "user:manager"));
        String other = submit(key, "alice"), own = submit(key, "admin");
        var due = Instant.now().minusSeconds(3600);
        for (String app : List.of(other, own)) tasks.setDueDate(task(app).getId(), Date.from(due));
        var items = list(key, "&kind=OVERDUE");
        assertThat(items).hasSize(2);
        assertThat(only(items, other).path("approvers").get(0).asText()).isEqualTo("manager");
        assertThat(only(items, other).path("dueAt").asText()).isNotBlank();
        // 管理员不是申请人时没有催办权，接口同样拒绝。
        assertThat(texts(only(items, other).path("actions"))).containsExactly("REASSIGN");
        send("/api/v1/applications/" + other + "/urge", "admin", Map.of("comment", "请尽快处理"), 403);
        assertThat(texts(only(items, own).path("actions"))).containsExactly("REASSIGN", "URGE");
        send("/api/v1/applications/" + own + "/urge", "admin", Map.of("comment", "请尽快处理"), 200);
        var cooled = only(list(key, "&kind=OVERDUE"), own);
        assertThat(texts(cooled.path("actions"))).containsExactly("REASSIGN");
        assertThat(Instant.parse(cooled.path("nextUrgeAt").asText())).isAfter(Instant.now());
    }

    @Test
    void contradictoryStateIsReportedWithoutOfferingAnyDecision() throws Exception {
        String key = publish(Map.of("assigneeRule", "user:manager"));
        String missing = submit(key, "alice"), misbound = submit(key, "alice"), ended = submit(key, "alice"), damaged = submit(key, "alice");
        runtime.deleteProcessInstance(instance(missing), "历史清理");
        runtime.setVariable(instance(misbound), "roundNo", 9);
        jdbc.update("UPDATE approval_submission_round SET status='CANCELLED',completed_by='admin',completed_at=submitted_at WHERE application_id=?", ended);
        tasks.setVariableLocal(task(damaged).getId(), "agentflowPriorApprovers", "{损坏");
        var items = list(key, "");
        assertThat(only(items, missing).path("reason").asText()).isEqualTo("INSTANCE_MISSING");
        assertThat(texts(only(items, missing).path("actions"))).containsExactly("INSTANCE_CONTROL");
        assertThat(only(items, misbound).path("reason").asText()).isEqualTo("INSTANCE_MISBOUND");
        assertThat(only(items, misbound).path("actions")).isEmpty();
        assertThat(only(items, ended).path("reason").asText()).isEqualTo("ROUND_ENDED");
        // 一份申请的证据损坏，不影响其他申请被查出。
        assertThat(only(items, damaged).path("reason").asText()).isEqualTo("EVIDENCE_UNREADABLE");
        assertThat(list(key, "&kind=STATE_MISMATCH")).hasSize(3);
        for (String app : List.of(missing, misbound, ended, damaged)) assertThat(conclusion(app)).isEqualTo("IN_APPROVAL");
    }

    @Test
    void normalWaitsAreListedOnlyOnRequestWithTheirActualReason() throws Exception {
        String approval = publish(Map.of("assigneeRule", "user:manager"));
        String timer = publish(List.of(node("review", NodeType.USER_TASK, Map.of("assigneeRule", "user:manager")), node("wait", NodeType.TIMER_WAIT, Map.of("timerDelaySeconds", "3600"))));
        String parent = publish(List.of(node("call", NodeType.SUB_PROCESS, new SubprocessPolicy(approval, 1, Map.of()).properties())));
        String waiting = submit(timer, "alice");
        send("/api/v1/tasks/" + task(waiting).getId() + "/actions", "manager", Map.of("action", "APPROVE", "expectedVersion", version(waiting)), 200);
        assertThat(tasks.createTaskQuery().processInstanceId(instance(waiting)).count()).isZero();
        assertThat(list(timer, "")).isEmpty();
        var timed = only(list(timer, "&kind=WAITING"), waiting);
        assertThat(timed.path("reason").asText()).isEqualTo("TIMER");
        assertThat(Instant.parse(timed.path("dueAt").asText())).isAfter(Instant.now());

        String calling = submit(parent, "alice");
        String child = jdbc.queryForObject("SELECT child_application_id FROM approval_subprocess_call WHERE parent_application_id=?", String.class, calling);
        assertThat(list(parent, "")).isEmpty();
        var called = only(list(parent, "&kind=WAITING"), calling);
        assertThat(called.path("reason").asText()).isEqualTo("CHILD_PROCESS");
        assertThat(called.path("relatedApplicationId").asText()).isEqualTo(child);

        String paused = submit(approval, "alice");
        send("/api/v1/applications/" + paused + "/rounds/1/runtime/pause", "admin", Map.of("expectedVersion", version(paused), "reason", "核对材料"), 200);
        remainOnly("bob");
        // 暂停期间不按人员或期限判断，也不提供改派。
        var suspended = only(list(approval, "&applicationId=" + paused + "&kind=WAITING"), paused);
        assertThat(suspended.path("reason").asText()).isEqualTo("PAUSED");
        assertThat(texts(suspended.path("actions"))).containsExactly("INSTANCE_CONTROL");
        assertThat(list(approval, "&applicationId=" + paused)).isEmpty();
        // 父申请已结束而子申请仍在审，属于父子状态不一致。
        jdbc.update("UPDATE approval_application SET status='CANCELLED' WHERE id=?", calling);
        assertThat(only(list(approval, "&kind=STATE_MISMATCH"), child).path("reason").asText()).isEqualTo("PARENT_ENDED");
    }

    @Test
    void pagesNeitherRepeatNorSkipWhenEarlierItemsAreHandledInBetween() throws Exception {
        String key = publish(Map.of("assigneeRule", "user:manager"));
        var all = new ArrayList<String>();
        for (int index = 0; index < 5; index++) { all.add(submit(key, "alice")); if (index != 2) tasks.setAssignee(task(all.get(index)).getId(), "cashier"); }
        var first = read(PATH + "?processKey=" + key + "&limit=2", "admin", 200);
        assertThat(first.path("items")).extracting(this::application).containsExactly(all.get(0), all.get(1));
        assertThat(first.path("scannedApplications").asInt()).isEqualTo(2);
        tasks.setAssignee(task(all.get(0)).getId(), "manager");
        var second = read(PATH + "?processKey=" + key + "&limit=2&cursor=" + first.path("nextCursor").asText(), "admin", 200);
        assertThat(second.path("items")).extracting(this::application).containsExactly(all.get(3), all.get(4));
        assertThat(second.has("nextCursor")).isFalse();
    }

    @Test
    void filtersAndScopeAreCheckedOnTheServer() throws Exception {
        String key = publish(Map.of("assigneeRule", "user:manager")); String app = submit(key, "alice");
        tasks.setAssignee(task(app).getId(), "cashier");
        assertThat(list(key, "&definitionVersion=1")).hasSize(1); assertThat(list(key, "&definitionVersion=2")).isEmpty();
        assertThat(list(key, "&from=2026-01-01")).hasSize(1); assertThat(list(key, "&to=2020-01-01")).isEmpty();
        for (String user : List.of("alice", "manager", "finance")) read(PATH, user, 403);
        doReturn(new Actor("other", "admin", Set.of("ADMIN"))).when(auth).authenticate("foreign-admin");
        var foreign = mvc.perform(get(PATH + "?applicationId=" + app).header("Authorization", "Bearer foreign-admin")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andReturn().getResponse().getContentAsString();
        assertThat(json.read(foreign, JsonNode.class).path("items")).isEmpty();
        assertThat(json.read(foreign, JsonNode.class).path("scannedApplications").asInt()).isZero();
        for (String query : List.of("kind=BROKEN", "limit=0", "limit=101", "definitionVersion=1", "tenantId=demo", "cursor=broken", "cursor=", "applicationId=1", "from=2026-02-30", "from=2026-02-02&to=2026-02-01"))
            assertThat(read(PATH + "?" + query, "admin", 400).path("code").asText()).as(query).isEqualTo("INVALID_OPERATIONS_QUERY");
    }

    private void remainOnly(String... users) {
        var remaining = List.of(users);
        doReturn(remaining).when(directory).approvers("demo");
        doAnswer(call -> ((List<?>) call.callRealMethod()).stream().filter(remaining::contains).toList()).when(directory).members(anyString(), any(), any());
    }
    private String publish(Map<String, String> review) { return publish(List.of(node("review", NodeType.USER_TASK, review))); }
    private String publish(List<Node> steps) {
        String key = "diagnosis-" + UUID.randomUUID();
        var nodes = new ArrayList<Node>(); nodes.add(new Node("start", "开始", NodeType.START, Map.of())); nodes.addAll(steps); nodes.add(new Node("end", "结束", NodeType.END, Map.of()));
        var edges = new ArrayList<Edge>();
        for (int index = 1; index < nodes.size(); index++) edges.add(new Edge("e" + index, nodes.get(index - 1).id(), nodes.get(index).id(), ""));
        var draft = definitions.create("demo", key, "诊断验证", new Graph(nodes, edges));
        definitions.publish(new Actor("demo", "admin", Set.of("ADMIN")), draft.id(), 0, "发布");
        return key;
    }
    private static Node node(String id, NodeType type, Map<String, String> properties) { return new Node(id, type == NodeType.USER_TASK ? "人工审批" : id, type, properties); }
    private String submit(String key, String applicant) throws Exception {
        String id = send("/api/v1/applications", applicant, Map.of("businessNo", UUID.randomUUID().toString(), "processKey", key, "definitionVersion", 1, "title", "诊断", "payload", Map.of()), 201).path("id").asText();
        send("/api/v1/applications/" + id + "/submit", applicant, Map.of("expectedVersion", 1), 200);
        return id;
    }
    private List<JsonNode> list(String key, String query) throws Exception {
        var result = new ArrayList<JsonNode>(); read(PATH + "?limit=100&processKey=" + key + query, "admin", 200).path("items").forEach(result::add); return result;
    }
    private String application(JsonNode item) { return item.path("applicationId").asText(); }
    private JsonNode only(List<JsonNode> items, String app) {
        var found = items.stream().filter(item -> application(item).equals(app)).toList(); assertThat(found).hasSize(1); return found.get(0);
    }
    private static List<String> texts(JsonNode values) { var result = new ArrayList<String>(); values.forEach(value -> result.add(value.asText())); return result; }
    private String instance(String app) { return jdbc.queryForObject("SELECT process_instance_id FROM approval_submission_round WHERE application_id=? AND round_no=1", String.class, app); }
    private Task task(String app) { return tasks.createTaskQuery().processInstanceId(instance(app)).singleResult(); }
    private long version(String app) { return jdbc.queryForObject("SELECT version FROM approval_application WHERE id=?", Long.class, app); }
    private String conclusion(String app) { return jdbc.queryForObject("SELECT status FROM approval_application WHERE id=?", String.class, app); }
    private int audits(String app) { return jdbc.queryForObject("SELECT COUNT(*) FROM audit_event WHERE application_id=?", Integer.class, app); }
    private String token(String user) { return "Bearer " + auth.login("demo", user, "demo").token(); }
    private JsonNode read(String path, String user, int expected) throws Exception {
        return json.read(mvc.perform(get(path).header("Authorization", token(user))).andExpect(status().is(expected)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }
    private JsonNode send(String path, String user, Map<String, Object> body, int expected) throws Exception {
        return json.read(mvc.perform(post(path).header("Authorization", token(user)).header("Idempotency-Key", UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON).content(json.write(body))).andExpect(status().is(expected)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }
}
