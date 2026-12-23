package io.agentflow.approval.process;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.auth.AuthService;
import io.agentflow.common.Actor;
import io.agentflow.common.DomainException;
import io.agentflow.common.JsonUtil;
import io.agentflow.definition.DefinitionApplicationService;
import io.agentflow.notification.InboxRepository;
import io.agentflow.organization.LocalOrganizationDirectory;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flowable.engine.TaskService;
import org.flowable.task.api.Task;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 原审批人离岗后，管理员把在途责任改派给有效人员；改派不等于批准，也不能绕过职责分离。
 * @author owlzhangfq@gmail.com
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:task-reassignment;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "agentflow.auth.demo-enabled=true"})
@AutoConfigureMockMvc
class TaskReassignmentIntegrationTest {
    @Autowired MockMvc mvc;
    @MockitoSpyBean AuthService auth;
    @Autowired JsonUtil json;
    @Autowired DefinitionApplicationService definitions;
    @Autowired TaskService tasks;
    @Autowired JdbcTemplate jdbc;
    @MockitoSpyBean LocalOrganizationDirectory directory;
    @MockitoSpyBean InboxRepository inbox;

    @Test
    void aTaskHeldByAnInactiveApproverMovesToAnEligibleOneWhoCompletesIt() throws Exception {
        String app = submitted(Map.of("assigneeRule", "user:manager"));
        Task task = pending(app).get(0);
        deactivate("manager");
        assertThat(read("/api/v1/workspace/tasks", "manager", 200).path("items")).isEmpty();

        var listed = read(runtime(app) + "/tasks", "admin", 200);
        assertThat(listed).hasSize(1);
        assertThat(listed.get(0).path("taskId").asText()).isEqualTo(task.getId());
        assertThat(listed.get(0).path("assignee").asText()).isEqualTo("manager");
        assertThat(listed.get(0).path("effectiveApprovers")).isEmpty();
        assertThat(read(targets(app, task), "admin", 200).toString()).contains("bob").doesNotContain("manager", "admin");

        var receipt = reassign(app, task, "bob", 2, 200);
        assertThat(receipt.path("previousAssignee").asText()).isEqualTo("manager");
        assertThat(receipt.path("assignee").asText()).isEqualTo("bob");
        assertThat(receipt.path("applicationVersion").asLong()).isEqualTo(3);
        assertThat(conclusion(app)).isEqualTo("IN_APPROVAL");
        assertThat(actions(app)).contains("REASSIGN").doesNotContain("APPROVE");
        assertThat(jdbc.queryForList("SELECT recipient_id FROM notification_inbox WHERE application_id=? AND kind='TASK_TRANSFERRED'", String.class, app)).containsExactly("bob");
        var event = read("/api/v1/applications/" + app + "/audit?action=REASSIGN", "admin", 200).path("items").get(0);
        assertThat(event.path("actor").asText()).isEqualTo("admin");
        assertThat(event.path("targetUser").asText()).isEqualTo("bob");
        assertThat(event.path("comment").asText()).isEqualTo("原审批人已离职");
        assertThat(read("/api/v1/operations/audit?applicationId=" + app + "&action=REASSIGN", "admin", 200).path("items")).hasSize(1);

        act(task, "bob", 3, 200);
        assertThat(conclusion(app)).isEqualTo("APPROVED");
    }

    @Test
    void pendingDelegationEndsWithTheReassignmentInsteadOfReturningToTheFormerOwner() throws Exception {
        String app = submitted(Map.of("assigneeRule", "user:manager"));
        Task task = pending(app).get(0);
        send("/api/v1/tasks/" + task.getId() + "/actions", "manager", Map.of("action", "DELEGATE", "targetUser", "finance", "expectedVersion", 2), 200, null);
        reassign(app, task, "bob", 3, 200);
        var current = tasks.createTaskQuery().taskId(task.getId()).singleResult();
        assertThat(current.getAssignee()).isEqualTo("bob");
        assertThat(current.getOwner()).isNull();
        assertThat(current.getDelegationState()).isNull();
        act(task, "bob", 4, 200);
        assertThat(conclusion(app)).isEqualTo("APPROVED");
    }

    @ParameterizedTest
    @CsvSource({"ALL,", "ANY,", "PERCENT,100"})
    void everyCountersignModeReplacesOneResponsibilityWithoutChangingTheDenominator(String mode, String percentage) throws Exception {
        var properties = new LinkedHashMap<>(Map.of("assigneeRule", "role:FINANCE", "approvalMode", mode));
        if (percentage != null) properties.put("approvalPercentage", percentage);
        String app = submitted(properties);
        Task finance = held(app, "finance");
        assertThat(read(targets(app, finance), "admin", 200).toString()).contains("bob").doesNotContain("admin", "finance");
        send(runtime(app) + "/tasks/" + finance.getId() + "/reassign", "admin", input("admin", 2), 422, null);
        reassign(app, finance, "bob", 2, 200);
        var view = read("/api/v1/tasks/" + finance.getId(), "bob", 200);
        assertThat(view.at("/countersign/total").asInt()).isEqualTo(2);
        assertThat(view.at("/countersign/completed").asInt()).isZero();
        act(finance, "bob", 3, 200);
        if (mode.equals("ANY")) assertThat(conclusion(app)).isEqualTo("APPROVED");
        else {
            assertThat(conclusion(app)).isEqualTo("IN_APPROVAL");
            act(held(app, "admin"), "admin", 4, 200);
            assertThat(conclusion(app)).isEqualTo("APPROVED");
        }
    }

    @Test
    void countersignMembershipStaysConsistentAndACompletedMemberCannotReceiveASecondVote() throws Exception {
        String app = submitted(Map.of("assigneeRule", "role:FINANCE", "approvalMode", "ALL"));
        Task finance = held(app, "finance"), admin = held(app, "admin");
        reassign(app, finance, "bob", 2, 200);
        var members = read("/api/v1/tasks/" + finance.getId() + "/countersign-members", "bob", 200);
        assertThat(members.path("pending").findValuesAsText("user")).containsExactlyInAnyOrder("admin", "bob");
        act(finance, "bob", 3, 200);
        doReturn(new Actor("demo", "auditor", Set.of("ADMIN", "APPROVER", "EMPLOYEE"))).when(auth).authenticate("second-admin");
        var rejected = mvc.perform(post(runtime(app) + "/tasks/" + admin.getId() + "/reassign").header("Authorization", "Bearer second-admin")
                .header("Idempotency-Key", UUID.randomUUID()).contentType(MediaType.APPLICATION_JSON).content(json.write(input("bob", 4))))
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        assertThat(json.read(rejected, JsonNode.class).path("code").asText()).isEqualTo("COUNTERSIGN_MEMBER_EXISTS");
        assertThat(held(app, "admin").getId()).isEqualTo(admin.getId());
    }

    @Test
    void responsibilityConstraintsStillExcludeTheApplicant() throws Exception {
        String app = submitted(Map.of("assigneeRule", "user:manager", "excludeApplicant", "true"), "bob");
        Task task = pending(app).get(0);
        assertThat(read(targets(app, task), "admin", 200).toString()).doesNotContain("bob");
        assertThat(send(runtime(app) + "/tasks/" + task.getId() + "/reassign", "admin", input("bob", 2), 422, null).path("code").asText())
                .isEqualTo("APPROVAL_RESPONSIBILITY_CONFLICT");
        // 启用职责约束的单人节点按候选人派发，没有直接责任人。
        assertThat(pending(app).get(0).getAssignee()).isNull();
        assertThat(actions(app)).doesNotContain("REASSIGN");
    }

    @Test
    void onlyACurrentAdministratorCanReassignAndInvalidTargetsLeaveTheTaskUntouched() throws Exception {
        String app = submitted(Map.of("assigneeRule", "user:manager"));
        Task task = pending(app).get(0); String path = runtime(app) + "/tasks/" + task.getId() + "/reassign";
        for (String user : List.of("alice", "manager", "finance")) {
            read(runtime(app) + "/tasks", user, 403);
            read(targets(app, task), user, 403);
            send(path, user, input("bob", 2), 403, null);
        }
        for (String target : List.of("cashier", "nobody", "admin", "manager")) send(path, "admin", input(target, 2), 422, null);
        send(path, "admin", input("bob", 1), 409, null);
        send(path, "admin", Map.of("targetUser", "bob", "reason", " ", "expectedVersion", 2), 400, null);
        send(path, "admin", Map.of("targetUser", "bob", "reason", "越权跳转", "expectedVersion", 2, "nodeId", "end"), 400, null);
        send(path + "?force=true", "admin", input("bob", 2), 400, null);
        send(path.replace("/rounds/1/", "/rounds/2/"), "admin", input("bob", 2), 404, null);
        send(path.replace(task.getId(), UUID.randomUUID().toString()), "admin", input("bob", 2), 404, null);
        String other = submitted(Map.of("assigneeRule", "user:manager"));
        send(runtime(other) + "/tasks/" + task.getId() + "/reassign", "admin", input("bob", 2), 404, null);
        doReturn(new Actor("other", "admin", Set.of("ADMIN"))).when(auth).authenticate("foreign-admin");
        mvc.perform(post(path).header("Authorization", "Bearer foreign-admin").header("Idempotency-Key", UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON).content(json.write(input("bob", 2)))).andExpect(status().isNotFound());
        assertThat(pending(app).get(0).getAssignee()).isEqualTo("manager");
        assertThat(actions(app)).doesNotContain("REASSIGN");
    }

    @Test
    void aPausedRoundMustResumeBeforeResponsibilityChanges() throws Exception {
        String app = submitted(Map.of("assigneeRule", "user:manager"));
        Task task = pending(app).get(0);
        send(runtime(app) + "/pause", "admin", Map.of("expectedVersion", 2, "reason", "核对责任"), 200, null);
        assertThat(send(runtime(app) + "/tasks/" + task.getId() + "/reassign", "admin", input("bob", 3), 409, null).path("code").asText())
                .isEqualTo("INSTANCE_PAUSED");
    }

    @Test
    void replayReturnsTheOriginalReceiptAndNotificationFailureRollsEverythingBack() throws Exception {
        String app = submitted(Map.of("assigneeRule", "user:manager"));
        Task task = pending(app).get(0); String path = runtime(app) + "/tasks/" + task.getId() + "/reassign";
        doAnswer(call -> { throw new DomainException("DEPENDENCY_UNAVAILABLE", "Notification failed"); }).when(inbox).append(anyString(), any());
        send(path, "admin", input("bob", 2), 503, null);
        assertThat(pending(app).get(0).getAssignee()).isEqualTo("manager");
        assertThat(actions(app)).doesNotContain("REASSIGN");
        doCallRealMethod().when(inbox).append(anyString(), any());
        String key = UUID.randomUUID().toString();
        var first = send(path, "admin", input("bob", 2), 200, key);
        assertThat(send(path, "admin", input("bob", 2), 200, key)).isEqualTo(first);
        assertThat(actions(app)).containsOnlyOnce("REASSIGN");
    }

    @Test
    void aDirectAssigneeWithoutCandidatesCannotReleaseButCanStillTransfer() throws Exception {
        String app = submitted(Map.of("assigneeRule", "user:manager"));
        Task task = pending(app).get(0);
        assertThat(allowed(task, "manager")).contains("TRANSFER", "APPROVE").doesNotContain("RELEASE");
        assertThat(decide(task, "manager", "RELEASE", 2, 422).path("code").asText()).isEqualTo("TASK_RELEASE_WITHOUT_CANDIDATE");
        assertThat(pending(app).get(0).getAssignee()).isEqualTo("manager");
        assertThat(read("/api/v1/tasks/" + task.getId(), "manager", 200).path("version").asLong()).isEqualTo(2);
        assertThat(actions(app)).doesNotContain("RELEASE");
        send("/api/v1/tasks/" + task.getId() + "/actions", "manager", Map.of("action", "TRANSFER", "targetUser", "bob", "expectedVersion", 2), 200, null);
        assertThat(allowed(task, "bob")).doesNotContain("RELEASE");
        act(task, "bob", 3, 200);
        assertThat(conclusion(app)).isEqualTo("APPROVED");
    }

    @Test
    void aClaimedPoolTaskCanBeReleasedAndTakenByAnotherCandidate() throws Exception {
        String app = submitted(Map.of("assigneeRule", "role:FINANCE"));
        Task task = pending(app).get(0);
        decide(task, "finance", "CLAIM", 2, 200);
        assertThat(allowed(task, "finance")).contains("RELEASE");
        decide(task, "finance", "RELEASE", 3, 200);
        assertThat(pending(app).get(0).getAssignee()).isNull();
        decide(task, "admin", "CLAIM", 4, 200);
        act(task, "admin", 5, 200);
        assertThat(conclusion(app)).isEqualTo("APPROVED");
    }

    @Test
    void releaseFollowsTheCandidatesThatRemainEligibleRatherThanTheCurrentHolder() throws Exception {
        String app = submitted(Map.of("assigneeRule", "role:FINANCE"));
        Task task = pending(app).get(0);
        decide(task, "finance", "CLAIM", 2, 200);
        send("/api/v1/tasks/" + task.getId() + "/actions", "finance", Map.of("action", "TRANSFER", "targetUser", "bob", "expectedVersion", 3), 200, null);
        // Bob 本人不在候选池，但池中仍有有效人员，可以退回候选池。
        assertThat(allowed(task, "bob")).contains("RELEASE");
        deactivate("finance", "admin");
        assertThat(allowed(task, "bob")).doesNotContain("RELEASE");
        assertThat(decide(task, "bob", "RELEASE", 4, 422).path("code").asText()).isEqualTo("TASK_RELEASE_WITHOUT_CANDIDATE");
        assertThat(pending(app).get(0).getAssignee()).isEqualTo("bob");
    }

    @Test
    void historicalAndProxyLinksAreNotCandidates() throws Exception {
        String app = submitted(Map.of("assigneeRule", "user:manager"));
        Task task = pending(app).get(0);
        for (String type : List.of("participant", FlowableProxyParticipation.PRINCIPAL_LINK)) tasks.addUserIdentityLink(task.getId(), "bob", type);
        assertThat(allowed(task, "manager")).doesNotContain("RELEASE");
        decide(task, "manager", "RELEASE", 2, 422);
        // 历史上已经无人办理的任务同样只认候选关系，不能凭其他链接办理。
        tasks.setAssignee(task.getId(), null);
        read("/api/v1/tasks/" + task.getId(), "bob", 403);
    }

    @Test
    void anAlreadyUnassignedLegacyTaskRecoversThroughAdministratorReassignment() throws Exception {
        String app = submitted(Map.of("assigneeRule", "user:manager"));
        Task task = pending(app).get(0);
        // 直接写成旧版本释放后留下的状态，不依赖现在已禁止的操作。
        tasks.setAssignee(task.getId(), null);
        read("/api/v1/tasks/" + task.getId(), "manager", 403);
        assertThat(read(runtime(app) + "/tasks", "admin", 200).get(0).path("effectiveApprovers")).isEmpty();
        reassign(app, task, "bob", 2, 200);
        act(task, "bob", 3, 200);
        assertThat(conclusion(app)).isEqualTo("APPROVED");
    }

    @Test
    void concurrentReleaseAndTransferApplyOnlyOnce() throws Exception {
        String app = submitted(Map.of("assigneeRule", "role:FINANCE"));
        Task task = pending(app).get(0); String path = "/api/v1/tasks/" + task.getId() + "/actions";
        decide(task, "finance", "CLAIM", 2, 200);
        var start = new java.util.concurrent.CountDownLatch(1); var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var release = pool.submit(() -> { start.await(); return raw(path, "finance", Map.of("action", "RELEASE", "expectedVersion", 3)); });
            var transfer = pool.submit(() -> { start.await(); return raw(path, "finance", Map.of("action", "TRANSFER", "targetUser", "bob", "expectedVersion", 3)); });
            start.countDown();
            int first = release.get(20, java.util.concurrent.TimeUnit.SECONDS), second = transfer.get(20, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(first == 200 ^ second == 200).as("release=%s transfer=%s", first, second).isTrue();
            assertThat(pending(app).get(0).getAssignee()).isEqualTo(first == 200 ? null : "bob");
            assertThat(actions(app).stream().filter(List.of("RELEASE", "TRANSFER")::contains)).hasSize(1);
        } finally { pool.shutdownNow(); }
    }

    private List<String> allowed(Task task, String user) throws Exception {
        var values = new java.util.ArrayList<String>();
        read("/api/v1/tasks/" + task.getId(), user, 200).path("allowedActions").forEach(value -> values.add(value.asText()));
        return values;
    }
    private JsonNode decide(Task task, String user, String action, long version, int expected) throws Exception {
        return send("/api/v1/tasks/" + task.getId() + "/actions", user, Map.of("action", action, "expectedVersion", version), expected, null);
    }
    private int raw(String path, String user, Map<String, Object> body) throws Exception {
        return mvc.perform(post(path).header("Authorization", token(user)).header("Idempotency-Key", UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON).content(json.write(body))).andReturn().getResponse().getStatus();
    }
    private void deactivate(String... users) {
        var inactive = Set.of(users);
        var remaining = directory.approvers("demo").stream().filter(value -> !inactive.contains(value)).toList();
        doReturn(remaining).when(directory).approvers("demo");
        for (String user : users) doReturn(false).when(directory).eligible("demo", user);
        doAnswer(call -> ((List<?>) call.callRealMethod()).stream().filter(value -> !inactive.contains(value)).toList())
                .when(directory).members(anyString(), any(), any());
    }
    private String submitted(Map<String, String> review) throws Exception { return submitted(review, "alice"); }
    private String submitted(Map<String, String> review, String applicant) throws Exception {
        String key = "reassign-" + UUID.randomUUID();
        var graph = new Graph(List.of(new Node("start", "开始", NodeType.START, Map.of()), new Node("review", "人工审批", NodeType.USER_TASK, review),
                new Node("end", "结束", NodeType.END, Map.of())), List.of(new Edge("begin", "start", "review", ""), new Edge("finish", "review", "end", "")));
        var draft = definitions.create("demo", key, "改派验证", graph);
        definitions.publish(new Actor("demo", "admin", Set.of("ADMIN")), draft.id(), 0, "发布");
        String id = send("/api/v1/applications", applicant, Map.of("businessNo", key, "processKey", key, "definitionVersion", 1, "title", "改派", "payload", Map.of()), 201, null).path("id").asText();
        send("/api/v1/applications/" + id + "/submit", applicant, Map.of("expectedVersion", 1), 200, null);
        return id;
    }
    private static String runtime(String app) { return "/api/v1/applications/" + app + "/rounds/1/runtime"; }
    private static String targets(String app, Task task) { return runtime(app) + "/tasks/" + task.getId() + "/targets"; }
    private static Map<String, Object> input(String target, long version) { return Map.of("targetUser", target, "reason", "原审批人已离职", "expectedVersion", version); }
    private JsonNode reassign(String app, Task task, String target, long version, int expected) throws Exception {
        return send(runtime(app) + "/tasks/" + task.getId() + "/reassign", "admin", input(target, version), expected, null);
    }
    private void act(Task task, String user, long version, int expected) throws Exception {
        send("/api/v1/tasks/" + task.getId() + "/actions", user, Map.of("action", "APPROVE", "expectedVersion", version), expected, null);
    }
    private List<Task> pending(String app) { return tasks.createTaskQuery().processVariableValueEquals("applicationId", app).list(); }
    private Task held(String app, String user) { return pending(app).stream().filter(task -> user.equals(task.getAssignee())).findFirst().orElseThrow(); }
    private String conclusion(String app) { return jdbc.queryForObject("SELECT status FROM approval_application WHERE id=?", String.class, app); }
    private List<String> actions(String app) { return jdbc.queryForList("SELECT action FROM audit_event WHERE application_id=?", String.class, app); }
    private String token(String user) { return "Bearer " + auth.login("demo", user, "demo").token(); }
    private JsonNode read(String path, String user, int expected) throws Exception {
        return json.read(mvc.perform(get(path).header("Authorization", token(user))).andExpect(status().is(expected)).andReturn().getResponse().getContentAsString(), JsonNode.class);
    }
    private JsonNode send(String path, String user, Map<String, Object> body, int expected, String key) throws Exception {
        return json.read(mvc.perform(post(path).header("Authorization", token(user)).header("Idempotency-Key", key == null ? UUID.randomUUID().toString() : key)
                .contentType(MediaType.APPLICATION_JSON).content(json.write(body))).andExpect(status().is(expected)).andReturn().getResponse().getContentAsString(), JsonNode.class);
    }
}
