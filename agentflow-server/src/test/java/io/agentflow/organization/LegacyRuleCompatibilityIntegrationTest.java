package io.agentflow.organization;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.auth.AuthService;
import io.agentflow.common.Actor;
import io.agentflow.common.JsonUtil;
import io.agentflow.definition.DefinitionApplicationService;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flowable.engine.TaskService;
import org.flowable.task.api.Task;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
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
 * 启用本地组织之前发布的流程仍使用身份源账号和角色；启用后应继续可用，并遵守当前人员启停。
 * @author owlzhangfq@gmail.com
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:legacy-rules;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "agentflow.auth.demo-enabled=true"})
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LegacyRuleCompatibilityIntegrationTest {
    private static final Actor ADMIN = new Actor("demo", "admin", Set.of("ADMIN"));
    @Autowired MockMvc mvc;
    @Autowired AuthService auth;
    @Autowired JsonUtil json;
    @Autowired DefinitionApplicationService definitions;
    @Autowired OrganizationService organization;
    @Autowired LocalOrganizationDirectory directory;
    @Autowired TaskService tasks;
    @Autowired JdbcTemplate jdbc;
    private String fixedApprover;
    private String roleCountersign;
    private String userCopy;
    private String roleCopy;

    /** 流程必须先于组织初始化发布，启用后不能再创建这类规则。 */
    @BeforeAll
    void publishBeforeOrganizationIsEnabled() {
        fixedApprover = publish(Map.of("assigneeRule", "user:manager"), null);
        roleCountersign = publish(Map.of("assigneeRule", "role:FINANCE", "approvalMode", "ALL"), null);
        userCopy = publish(Map.of("assigneeRule", "user:manager"), "user:bob");
        roleCopy = publish(Map.of("assigneeRule", "user:manager"), "role:FINANCE");
        organization.initialize(ADMIN);
        for (String user : List.of("admin", "manager", "finance", "bob", "alice")) organization.createPerson(ADMIN, user, user, true, true);
    }

    @BeforeEach
    void everyoneIsActive() { jdbc.update("UPDATE organization_person SET active=TRUE WHERE tenant_id='demo'"); }

    @Test
    void legacyRoleCountersignKeepsItsMembersButSkipsInactivePeople() throws Exception {
        String app = submitted(roleCountersign);
        assertThat(pending(app)).extracting(Task::getAssignee).containsExactlyInAnyOrder("admin", "finance");
        deactivate("finance");
        assertThat(pending(submitted(roleCountersign))).extracting(Task::getAssignee).containsExactly("admin");
        deactivate("admin");
        assertThat(submit(created(roleCountersign), 422).path("code").asText()).isEqualTo("COUNTERSIGN_NO_MEMBERS");
    }

    @Test
    void legacyCopyRulesStillReachActiveRecipientsOnly() throws Exception {
        assertThat(recipients(submitted(userCopy))).containsExactly("bob");
        assertThat(recipients(submitted(roleCopy))).containsExactly("admin", "finance");
        deactivate("bob"); deactivate("finance");
        assertThat(submit(created(userCopy), 422).path("code").asText()).isEqualTo("COPY_RECIPIENT_UNAVAILABLE");
        assertThat(recipients(submitted(roleCopy))).containsExactly("admin");
    }

    @Test
    void aStoppedFixedApproverBlocksSubmissionAndTheDraftRemainsUsableAfterRecovery() throws Exception {
        deactivate("manager");
        String app = created(fixedApprover);
        assertThat(submit(app, 422).path("code").asText()).isEqualTo("ORGANIZATION_NO_APPROVERS");
        assertThat(pending(app)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT status FROM approval_application WHERE id=?", String.class, app)).isEqualTo("DRAFT");
        everyoneIsActive();
        submit(app, 200);
        assertThat(pending(app)).extracting(Task::getAssignee).containsExactly("manager");
    }

    @Test
    void rolesOutsideTheIdentitySourceNeverResolveToPeople() {
        assertThat(directory.members("demo", Set.of(), Set.of("UNKNOWN"))).isEmpty();
        assertThat(directory.copyMembers("demo", "role:UNKNOWN")).isEmpty();
        assertThat(directory.copyMembers("demo", "user:nobody")).isEmpty();
    }

    private void deactivate(String user) { jdbc.update("UPDATE organization_person SET active=FALSE WHERE tenant_id='demo' AND subject=?", user); }
    private String publish(Map<String, String> review, String copyRule) {
        String key = "legacy-" + UUID.randomUUID();
        var nodes = new java.util.ArrayList<>(List.of(new Node("start", "开始", NodeType.START, Map.of()), new Node("review", "审批", NodeType.USER_TASK, new HashMap<>(review)),
                new Node("end", "结束", NodeType.END, Map.of())));
        var edges = new java.util.ArrayList<>(List.of(new Edge("finish", "review", "end", "")));
        if (copyRule == null) edges.add(new Edge("begin", "start", "review", ""));
        else {
            nodes.add(new Node("copy", "抄送", NodeType.COPY, Map.of("recipientRule", copyRule)));
            edges.add(new Edge("begin", "start", "copy", "")); edges.add(new Edge("next", "copy", "review", ""));
        }
        var draft = definitions.create("demo", key, "启用组织前的流程", new Graph(nodes, edges));
        definitions.publish(ADMIN, draft.id(), 0, "启用组织前发布");
        return key;
    }
    private List<String> recipients(String app) {
        return jdbc.queryForList("SELECT recipient_id FROM notification_inbox WHERE application_id=? AND kind='APPLICATION_COPIED' ORDER BY recipient_id", String.class, app);
    }
    private List<Task> pending(String app) { return tasks.createTaskQuery().processVariableValueEquals("applicationId", app).list(); }
    private String submitted(String key) throws Exception { String app = created(key); submit(app, 200); return app; }
    private String created(String key) throws Exception {
        return send("/api/v1/applications", Map.of("businessNo", UUID.randomUUID().toString(), "processKey", key, "definitionVersion", 1, "title", "旧规则", "payload", Map.of()), 201).path("id").asText();
    }
    private JsonNode submit(String app, int expected) throws Exception { return send("/api/v1/applications/" + app + "/submit", Map.of("expectedVersion", 1), expected); }
    private JsonNode send(String path, Map<String, Object> body, int expected) throws Exception {
        return json.read(mvc.perform(post(path).header("Authorization", "Bearer " + auth.login("demo", "alice", "demo").token())
                .contentType(MediaType.APPLICATION_JSON).content(json.write(body))).andExpect(status().is(expected)).andReturn().getResponse().getContentAsString(), JsonNode.class);
    }
}
