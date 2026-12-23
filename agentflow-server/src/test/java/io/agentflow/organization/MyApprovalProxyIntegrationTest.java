package io.agentflow.organization;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.approval.process.FlowableApprovalProxyNotifications;
import io.agentflow.auth.AuthService;
import io.agentflow.common.Actor;
import io.agentflow.common.JsonUtil;
import io.agentflow.definition.DefinitionApplicationService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flowable.engine.TaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import static io.agentflow.definition.DefinitionModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 审批人自助代理与全流程范围：身份固定为本人，新版本自动覆盖，越权与重叠被拒绝。
 * @author owlzhangfq@gmail.com
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:my-proxy;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "agentflow.auth.demo-enabled=false",
        "agentflow.sla.reminders-enabled=false", "agentflow.organization.self-service-proxies-enabled=true"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class MyApprovalProxyIntegrationTest {
    private static final String PATH = "/my-approval-proxies";
    @Autowired MockMvc mvc;
    @Autowired JsonUtil json;
    @Autowired OrganizationService organization;
    @Autowired ApprovalProxyService proxies;
    @Autowired DefinitionApplicationService definitions;
    @Autowired TaskService tasks;
    @Autowired JdbcTemplate jdbc;
    @Autowired FlowableApprovalProxyNotifications notifications;
    @MockitoSpyBean AuthService auth;
    private Actor admin;
    private OrganizationPerson principal, substitute, other;
    private String applicantToken, principalToken, substituteToken, otherToken;
    private DefinitionDraft definition;

    @BeforeEach
    void setup() {
        admin = new Actor("my-proxy-" + UUID.randomUUID(), "administrator", Set.of("ADMIN"));
        organization.initialize(admin);
        principal = organization.createPerson(admin, "principal", "原审批人", true, true);
        substitute = organization.createPerson(admin, "substitute", "代理人", true, true);
        other = organization.createPerson(admin, "other", "旁观者", true, true);
        organization.createPerson(admin, "applicant", "申请人", true, false);
        applicantToken = identity("applicant", Set.of("EMPLOYEE"));
        principalToken = identity("principal", Set.of("APPROVER"));
        substituteToken = identity("substitute", Set.of("APPROVER"));
        otherToken = identity("other", Set.of("APPROVER"));
        definition = publish("proxy-" + UUID.randomUUID());
    }

    @Test
    void processScopeCoversExistingAndLaterVersionsUntilThePrincipalRevokesIt() throws Exception {
        String first = submit(definition);
        var receipt = write(PATH, principalToken, input("PROCESS"), 201);
        var next = publish(definition.key());
        String second = submit(next);
        assertThat(next.version()).isEqualTo(2);
        for (String task : List.of(first, second)) {
            assertThat(read("/tasks/" + task, substituteToken, 200).path("canActDirectly").asBoolean()).isFalse();
            read("/tasks/" + task, otherToken, 403);
        }
        assertThat(read("/workspace/tasks", substituteToken, 200).path("total").asInt()).isEqualTo(2);
        notifications.candidates(Instant.now(), null).forEach(notifications::pending);
        assertThat(jdbc.queryForObject("SELECT COUNT(DISTINCT task_id) FROM approval_proxy_notification WHERE proxy_id=?", Integer.class, receipt.path("proxyId").asText())).isEqualTo(2);
        write("/tasks/" + second + "/actions", substituteToken, Map.of("action", "APPROVE", "expectedVersion", 2, "comment", "代为审批", "proxyId", receipt.path("proxyId").asText()), 200);

        String revoke = PATH + "/" + receipt.path("proxyId").asText() + "/revoke";
        write(revoke, substituteToken, Map.of("expectedRevision", 1, "reason", "不能替对方撤销"), 404);
        write(revoke, principalToken, Map.of("expectedRevision", 1, "reason", "已返岗"), 200);
        read("/tasks/" + first, substituteToken, 403);
    }

    @Test
    void versionScopeRemainsTheDefaultAndOverlapsAreRejectedAcrossVersions() throws Exception {
        write(PATH, principalToken, input(null), 201);
        var next = publish(definition.key());
        read("/tasks/" + submit(definition), substituteToken, 200);
        read("/tasks/" + submit(next), substituteToken, 403);
        assertThat(write(PATH, principalToken, input("PROCESS"), 422).path("code").asText()).isEqualTo("APPROVAL_PROXY_OVERLAP");
        // 另一版本单独授权不冲突；其他流程不受影响。
        definition = next;
        write(PATH, principalToken, input("VERSION"), 201);
        definition = publish("proxy-" + UUID.randomUUID());
        write(PATH, principalToken, input("PROCESS"), 201);
    }

    @Test
    void eachPersonOnlySeesAndCreatesTheirOwnRecords() throws Exception {
        var forged = new HashMap<>(input("PROCESS"));
        forged.put("principalId", other.id());
        write(PATH, principalToken, forged, 400);
        write(PATH, applicantToken, input("PROCESS"), 422);
        write(PATH, principalToken, input("PROCESS"), 201);
        var mine = read(PATH, principalToken, 200);
        assertThat(mine.path("canCreate").asBoolean()).isTrue();
        assertThat(mine.path("items")).hasSize(1);
        assertThat(mine.path("items").get(0).path("proxy").path("scope").asText()).isEqualTo("PROCESS");
        assertThat(read(PATH, substituteToken, 200).path("items")).hasSize(1);
        assertThat(read(PATH, otherToken, 200).path("items")).isEmpty();
        assertThat(read(PATH, applicantToken, 200).path("canCreate").asBoolean()).isFalse();
    }

    @Test
    void optionsListOtherApproversAndTheLatestVersionOfEachProcess() throws Exception {
        var next = publish(definition.key());
        var options = read(PATH + "/options", principalToken, 200);
        assertThat(options.path("people").findValuesAsText("displayName")).containsExactlyInAnyOrder("代理人", "旁观者");
        assertThat(options.path("people").get(0).has("subject")).isFalse();
        assertThat(options.path("processes").findValuesAsText("definitionId")).containsExactly(next.id().toString());
        assertThat(read(PATH + "/options?person=代理&process=none", principalToken, 200).path("people")).hasSize(1);
        assertThat(read(PATH + "/options?person=%25", principalToken, 200).path("people")).isEmpty();
        read(PATH + "/options", applicantToken, 422);
    }

    private Map<String, Object> input(String scope) {
        var body = new HashMap<String, Object>(Map.of("definitionId", definition.id(), "substituteId", substitute.id(),
                "startsAt", Instant.now().minusSeconds(60).toString(), "endsAt", Instant.now().plusSeconds(3600).toString(), "reason", "休假代办"));
        if (scope != null) body.put("scope", scope);
        return body;
    }
    private DefinitionDraft publish(String key) {
        var graph = new Graph(List.of(new Node("start", "开始", NodeType.START, Map.of()),
                new Node("review", "审批", NodeType.USER_TASK, Map.of("assigneeRule", "role:ORG_PERSON_" + principal.id())), new Node("end", "结束", NodeType.END, Map.of())),
                List.of(new Edge("first", "start", "review", ""), new Edge("last", "review", "end", "")));
        var draft = definitions.create(admin.tenantId(), key, "自助代理", graph);
        return definitions.publish(admin, draft.id(), draft.revision(), "发布");
    }
    private String submit(DefinitionDraft target) throws Exception {
        String id = write("/applications", applicantToken, Map.of("businessNo", UUID.randomUUID().toString(), "processKey", target.key(),
                "definitionVersion", target.version(), "title", "代理验证", "payload", Map.of("amount", 1)), 201).path("id").asText();
        write("/applications/" + id + "/submit", applicantToken, Map.of("expectedVersion", 1), 200);
        return tasks.createTaskQuery().processVariableValueEquals("applicationId", id).singleResult().getId();
    }
    private String identity(String subject, Set<String> roles) {
        String token = UUID.randomUUID().toString();
        doReturn(new Actor(admin.tenantId(), subject, roles)).when(auth).authenticate(token);
        return token;
    }
    private JsonNode write(String path, String token, Object body, int expected) throws Exception {
        return json.read(mvc.perform(post("/api/v1" + path).header("Idempotency-Key", UUID.randomUUID().toString()).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(json.write(body))).andExpect(status().is(expected)).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }
    private JsonNode read(String path, String token, int expected) throws Exception {
        return json.read(mvc.perform(get(java.net.URI.create("/api/v1" + path.replace("代理", "%E4%BB%A3%E7%90%86"))).header("Authorization", "Bearer " + token))
                .andExpect(status().is(expected)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }
}
