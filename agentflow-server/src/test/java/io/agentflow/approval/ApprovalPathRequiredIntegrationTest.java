package io.agentflow.approval;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.auth.AuthService;
import io.agentflow.common.Actor;
import io.agentflow.common.JsonUtil;
import io.agentflow.definition.DefinitionApplicationService;
import io.agentflow.definition.DefinitionValidationException;
import io.agentflow.support.LegacyDefinitions;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flowable.engine.HistoryService;
import org.flowable.engine.RuntimeService;
import org.flowable.engine.TaskService;
import org.flowable.task.api.Task;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static io.agentflow.definition.DefinitionModels.*;
import static io.agentflow.support.MutationRequests.post;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 没有人工审批的完成路径不能发布；历史上已发布的此类版本也不能把申请留在无实例的审批中状态。
 * @author owlzhangfq@gmail.com
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:approval-path-required;DB_CLOSE_DELAY=-1", "agentflow.auth.demo-enabled=true"})
@AutoConfigureMockMvc
class ApprovalPathRequiredIntegrationTest {
    private static final Actor ADMIN = new Actor("demo", "admin", Set.of("ADMIN"));
    @Autowired MockMvc mvc;
    @Autowired AuthService auth;
    @Autowired JsonUtil json;
    @Autowired DefinitionApplicationService definitions;
    @Autowired ApplicationContext context;
    @Autowired TaskService tasks;
    @Autowired RuntimeService runtime;
    @Autowired HistoryService history;

    @Test
    void publishingRejectsAConditionalBypassButKeepsTheDraftEditable() {
        var draft = definitions.create("demo", key(), "小额免审", bypass());

        var failure = catchThrowableOfType(DefinitionValidationException.class,
                () -> definitions.publish(ADMIN, draft.id(), 0, "小额直接结束"));

        assertThat(failure).isNotNull();
        assertThat(failure.errors()).containsExactly("APPROVAL_PATH_REQUIRED:end");
        var saved = definitions.get("demo", draft.id());
        assertThat(saved.status()).isEqualTo(DraftStatus.DRAFT);
        assertThat(saved.revision()).isZero();
        // 设计者把默认分支接到审批节点后，同一草稿即可发布。
        var fixed = definitions.update("demo", draft.id(), "小额免审", reviewed(), 0);
        assertThat(definitions.publish(ADMIN, draft.id(), fixed.revision(), "补齐审批").status()).isEqualTo(DraftStatus.PUBLISHED);
    }

    @Test
    void preflightReportsAProcessWithoutAnyApproval() throws Exception {
        var empty = new Graph(List.of(new Node("start", "开始", NodeType.START, Map.of()), new Node("end", "结束", NodeType.END, Map.of())),
                List.of(new Edge("se", "start", "end", "")));
        mvc.perform(post("/api/v1/process-definitions/validate").header("Authorization", token("admin"))
                        .contentType(MediaType.APPLICATION_JSON).content(json.write(Map.of("graph", empty))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.errors.length()").value(1))
                .andExpect(jsonPath("$.errors[0]").value("APPROVAL_PATH_REQUIRED:end"));
    }

    @Test
    void submittingThroughALegacyBypassRollsBackAndTheDraftStaysUsable() throws Exception {
        String key = publishedBeforeTheCheck();
        String id = created(key, "50");

        submit(id, 1).andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("code").value("APPROVAL_PATH_REQUIRED"));

        application(id).andExpect(jsonPath("status").value("DRAFT")).andExpect(jsonPath("version").value(1));
        mvc.perform(get("/api/v1/applications/" + id + "/rounds").header("Authorization", token("alice")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        assertThat(history.createHistoricProcessInstanceQuery().variableValueEquals("applicationId", id).count()).isZero();
        mvc.perform(post("/api/v1/applications/" + id + "/cancel").header("Authorization", token("alice"))
                        .contentType(MediaType.APPLICATION_JSON).content(json.write(Map.of("expectedVersion", 1))))
                .andExpect(status().isOk()).andExpect(jsonPath("status").value("CANCELLED"));
    }

    @Test
    void aLegacyVersionStillRunsWhenTheActualPathReachesAnApprover() throws Exception {
        String id = created(publishedBeforeTheCheck(), "500");
        submit(id, 1).andExpect(status().isOk()).andExpect(jsonPath("status").value("IN_APPROVAL"));
        Task task = tasks.createTaskQuery().processVariableValueEquals("applicationId", id).singleResult();
        mvc.perform(post("/api/v1/tasks/" + task.getId() + "/actions").header("Authorization", token("manager"))
                        .contentType(MediaType.APPLICATION_JSON).content(json.write(Map.of("action", "APPROVE", "expectedVersion", 2))))
                .andExpect(status().isOk()).andExpect(jsonPath("applicationStatus").value("APPROVED"));
    }

    @Test
    void anAdministratorCanTerminateAnApplicationWhoseInstanceNoLongerExists() throws Exception {
        String id = created(publishedBeforeTheCheck(), "500");
        submit(id, 1).andExpect(status().isOk());
        String instanceId = tasks.createTaskQuery().processVariableValueEquals("applicationId", id).singleResult().getProcessInstanceId();
        // 还原修复前的历史现场：引擎实例已经结束，申请和轮次仍停在审批中。
        runtime.deleteProcessInstance(instanceId, "legacy ended without approval");
        String control = "/api/v1/applications/" + id + "/rounds/1/runtime";
        mvc.perform(get(control).header("Authorization", token("alice"))).andExpect(status().isOk())
                .andExpect(jsonPath("state").value("UNAVAILABLE")).andExpect(jsonPath("canTerminate").value(false));
        mvc.perform(get(control).header("Authorization", token("admin"))).andExpect(status().isOk())
                .andExpect(jsonPath("state").value("UNAVAILABLE")).andExpect(jsonPath("canPause").value(false))
                .andExpect(jsonPath("canResume").value(false)).andExpect(jsonPath("canTerminate").value(true));
        var input = json.write(Map.of("expectedVersion", 2, "reason", "实例已不存在，请申请人重新发起"));
        for (String action : List.of("pause", "resume")) mvc.perform(post(control + "/" + action).header("Authorization", token("admin"))
                .contentType(MediaType.APPLICATION_JSON).content(input)).andExpect(status().isNotFound());
        mvc.perform(post(control + "/terminate").header("Authorization", token("alice"))
                .contentType(MediaType.APPLICATION_JSON).content(input)).andExpect(status().isForbidden());
        mvc.perform(post(control + "/terminate").header("Authorization", token("admin"))
                        .contentType(MediaType.APPLICATION_JSON).content(input))
                .andExpect(status().isOk()).andExpect(jsonPath("state").value("ENDED")).andExpect(jsonPath("applicationVersion").value(3));
        application(id).andExpect(jsonPath("status").value("CANCELLED"));
        mvc.perform(get("/api/v1/applications/" + id + "/rounds").header("Authorization", token("alice")))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].status").value("CANCELLED"));
    }

    private String publishedBeforeTheCheck() {
        return LegacyDefinitions.publish(context, definitions.create("demo", key(), "历史免审流程", bypass())).key();
    }

    private static Graph bypass() { return graph("end"); }
    private static Graph reviewed() { return graph("manager"); }

    private static Graph graph(String defaultTarget) {
        return new Graph(List.of(new Node("start", "开始", NodeType.START, Map.of()),
                new Node("route", "金额判断", NodeType.EXCLUSIVE_GATEWAY, Map.of()),
                new Node("manager", "主管审批", NodeType.USER_TASK, Map.of("assigneeRule", "user:manager")),
                new Node("end", "结束", NodeType.END, Map.of())),
                List.of(new Edge("sr", "start", "route", ""), new Edge("rm", "route", "manager", "amount >= 100"),
                        new Edge("rd", "route", defaultTarget, "", true), new Edge("me", "manager", "end", "")));
    }

    private String created(String key, String amount) throws Exception {
        return json.read(mvc.perform(post("/api/v1/applications").header("Authorization", token("alice"))
                        .contentType(MediaType.APPLICATION_JSON).content(json.write(Map.of("businessNo", "AP-" + UUID.randomUUID(),
                                "processKey", key, "definitionVersion", 1, "title", "免审验证", "payload", Map.of("amount", amount)))))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString(), JsonNode.class).path("id").asText();
    }

    private ResultActions submit(String id, long version) throws Exception {
        return mvc.perform(post("/api/v1/applications/" + id + "/submit").header("Authorization", token("alice"))
                .contentType(MediaType.APPLICATION_JSON).content(json.write(Map.of("expectedVersion", version))));
    }

    private ResultActions application(String id) throws Exception {
        return mvc.perform(get("/api/v1/applications/" + id).header("Authorization", token("alice"))).andExpect(status().isOk());
    }

    private String token(String user) { return "Bearer " + auth.login("demo", user, "demo").token(); }
    private static String key() { return "path-" + UUID.randomUUID(); }
}
