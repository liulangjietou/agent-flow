package io.agentflow.approval.process;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.auth.AuthService;
import io.agentflow.common.Actor;
import io.agentflow.common.JsonUtil;
import io.agentflow.definition.DefinitionApplicationService;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flowable.engine.TaskService;
import org.flowable.task.api.Task;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import static io.agentflow.definition.DefinitionModels.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 退回到指定节点、同意后追加审批人，以及会签按票统计驳回。
 * @author owlzhangfq@gmail.com
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:task-routing;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "agentflow.auth.demo-enabled=true"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class TaskRoutingIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired AuthService auth;
    @Autowired JsonUtil json;
    @Autowired DefinitionApplicationService definitions;
    @Autowired TaskService tasks;
    @Autowired JdbcTemplate jdbc;

    @Test
    void returnsToACompletedNodeAndReopensEveryLaterNode() throws Exception {
        String id = submit(chain(Map.of("assigneeRule", "user:manager"), Map.of("assigneeRule", "user:finance"),
                Map.of("assigneeRule", "role:APPROVER", "differentApproverFrom", "n1,n2")));
        act(id, "manager", "APPROVE", 200);
        act(id, "finance", "APPROVE", 200);
        Task third = task(id);
        assertThat(options(third, "bob").path("returnTargets").findValuesAsText("nodeId")).containsExactly("n1", "n2");
        assertThat(options(third, "bob").path("returnTargets").findValuesAsText("nodeName")).containsExactly("节点1", "节点2");
        write(third, "return-to-node", "bob", Map.of("targetNodeId", "n1", "expectedVersion", version(id)), 400);
        assertThat(code(write(third, "return-to-node", "bob", Map.of("targetNodeId", "n3", "comment", "原因", "expectedVersion", version(id)), 422)))
                .isEqualTo("TASK_RETURN_TARGET_UNAVAILABLE");
        write(third, "return-to-node", "bob", Map.of("targetNodeId", "n1", "comment", "金额需要重新核对", "expectedVersion", version(id)), 200);

        assertThat(application(id).path("status").asText()).isEqualTo("IN_APPROVAL");
        assertThat(application(id).path("roundNo").asInt()).isEqualTo(1);
        assertThat(task(id).getTaskDefinitionKey()).isEqualTo("n1");
        assertThat(options(task(id), "manager").path("returnTargets")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notification_inbox WHERE application_id=? AND recipient_id='manager' AND task_id=?", Integer.class, id, task(id).getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT payload_json FROM audit_event WHERE application_id=? AND action='RETURN_TO_NODE'", String.class, id)).contains("退回至「节点1」：金额需要重新核对");
        // 退回人仍能查看申请，重新办理后再次经过全部节点。
        get("/applications/" + id, "bob", 200);
        act(id, "manager", "APPROVE", 200);
        assertThat(options(task(id), "finance").path("returnTargets").findValuesAsText("nodeId")).containsExactly("n1");
        act(id, "finance", "APPROVE", 200);
        assertThat(options(task(id), "bob").path("returnTargets").findValuesAsText("nodeId")).containsExactly("n1", "n2");
        act(id, "bob", "APPROVE", 200);
        assertThat(application(id).path("status").asText()).isEqualTo("APPROVED");
        get("/applications/" + id + "/rounds/1/diagram", "employee", 200);
    }

    @Test
    void returningAcrossACountersignStartsItsVotesFromZero() throws Exception {
        String id = submit(chain(Map.of("assigneeRule", "user:manager"), Map.of("assigneeRule", "role:FINANCE", "approvalMode", "ALL"),
                Map.of("assigneeRule", "user:bob")));
        act(id, "manager", "APPROVE", 200);
        act(id, "admin", "APPROVE", 200);
        // 会签中途退回：已有一票作废，另一人的待办结束。
        Task second = assigned(id, "finance");
        write(second, "return-to-node", "finance", Map.of("targetNodeId", "n1", "comment", "资料不全", "expectedVersion", version(id)), 200);
        assertThat(all(id)).hasSize(1);
        act(id, "manager", "APPROVE", 200);
        assertThat(all(id)).hasSize(2);
        var progress = get("/tasks/" + assigned(id, "admin").getId(), "admin", 200).path("countersign");
        assertThat(progress.path("completed").asInt()).isZero();
        assertThat(get("/tasks/" + assigned(id, "admin").getId() + "/countersign-members", "admin", 200).path("completedUsers")).isEmpty();
        act(id, "admin", "APPROVE", 200);
        assertThat(get("/tasks/" + assigned(id, "finance").getId() + "/countersign-members", "finance", 200).path("completedUsers")).hasSize(1);
        act(id, "finance", "APPROVE", 200);
        // 从普通节点退回到已完成的会签节点，重新产生全部会签待办。
        write(task(id), "return-to-node", "bob", Map.of("targetNodeId", "n2", "comment", "请会签人再次确认", "expectedVersion", version(id)), 200);
        assertThat(all(id)).hasSize(2).allMatch(item -> "n2".equals(item.getTaskDefinitionKey()));
    }

    @Test
    void parallelBranchesDoNotOfferUnsafeTargets() throws Exception {
        var approval = Map.of("assigneeRule", "user:manager");
        var graph = new Graph(List.of(node("start", NodeType.START, Map.of()), node("first", NodeType.USER_TASK, approval), node("fork", NodeType.PARALLEL_GATEWAY, Map.of()),
                node("left", NodeType.USER_TASK, approval), node("right", NodeType.USER_TASK, Map.of("assigneeRule", "user:bob")), node("join", NodeType.PARALLEL_GATEWAY, Map.of()),
                node("last", NodeType.USER_TASK, Map.of("assigneeRule", "user:finance")), node("end", NodeType.END, Map.of())),
                List.of(edge("start", "first"), edge("first", "fork"), edge("fork", "left"), edge("fork", "right"), edge("left", "join"), edge("right", "join"), edge("join", "last"), edge("last", "end")));
        String id = submit(graph);
        act(id, "manager", "APPROVE", 200);
        assertThat(options(assigned(id, "bob"), "bob").path("returnTargets")).isEmpty();
        act(id, "manager", "APPROVE", 200);
        act(id, "bob", "APPROVE", 200);
        assertThat(options(task(id), "finance").path("returnTargets")).isEmpty();
    }

    @Test
    void appendedApproverMustAlsoApproveAndTheFirstApproverCannotDecideTwice() throws Exception {
        String id = submit(chain(Map.of("assigneeRule", "role:FINANCE"), Map.of("assigneeRule", "role:APPROVER", "differentApproverFrom", "n1")));
        Task first = task(id);
        assertThat(options(first, "finance").path("additionalApprovers").toString()).contains("bob").doesNotContain("\"finance\"");
        write(first, "additional-approver", "finance", Map.of("targetUser", "finance", "expectedVersion", version(id)), 422);
        write(first, "additional-approver", "finance", Map.of("targetUser", "alice", "expectedVersion", version(id)), 200);
        assertThat(task(id).getId()).isEqualTo(first.getId());
        assertThat(task(id).getAssignee()).isEqualTo("alice");
        get("/tasks/" + first.getId(), "finance", 403);
        get("/applications/" + id, "finance", 200);
        // 被追加的人不能把责任释放回候选池，也不能转回已经同意的人。
        assertThat(get("/tasks/" + first.getId(), "alice", 200).path("allowedActions").toString()).doesNotContain("RELEASE");
        assertThat(code(action(first, "alice", "RELEASE", id, 422))).isEqualTo("TASK_RELEASE_AFTER_APPROVAL");
        assertThat(get("/tasks/" + first.getId() + "/recipients", "alice", 200).toString()).doesNotContain("finance");
        write(first, "additional-approver", "alice", Map.of("targetUser", "bob", "comment", "再请复核", "expectedVersion", version(id)), 200);
        act(id, "bob", "APPROVE", 200);
        // 三人都计入第一节点批准人，第二节点必须由其他人办理。
        assertThat(task(id).getTaskDefinitionKey()).isEqualTo("n2");
        for (String approved : List.of("finance", "alice", "bob")) get("/tasks/" + task(id).getId(), approved, 403);
        get("/applications/" + id, "finance", 200);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_event WHERE application_id=? AND action='APPEND_APPROVER'", Integer.class, id)).isEqualTo(2);
        act(id, "manager", "APPROVE", 200);
        assertThat(application(id).path("status").asText()).isEqualTo("APPROVED");
    }

    @Test
    void rejectionVotesEndTheRoundOnlyWhenApprovalBecomesImpossible() throws Exception {
        var voting = Map.of("assigneeRule", "role:APPROVER", "approvalMode", "PERCENT", "approvalPercentage", "50", "rejectionPolicy", "VOTE");
        String passed = submit(chain(voting));
        var members = all(passed);
        int total = members.size(), required = (total + 1) / 2;
        for (int index = 0; index < total - required; index++) act(passed, members.get(index).getAssignee(), "REJECT", 200);
        var progress = get("/tasks/" + members.get(total - 1).getId(), members.get(total - 1).getAssignee(), 200).path("countersign");
        assertThat(progress.path("rejected").asInt()).isEqualTo(total - required);
        assertThat(progress.path("completed").asInt()).isZero();
        for (int index = total - required; index < total; index++) {
            assertThat(application(passed).path("status").asText()).isEqualTo("IN_APPROVAL");
            act(passed, members.get(index).getAssignee(), "APPROVE", 200);
        }
        assertThat(application(passed).path("status").asText()).isEqualTo("APPROVED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_event WHERE application_id=? AND action='VOTE_REJECT'", Integer.class, passed)).isEqualTo(total - required);

        String rejected = submit(chain(voting));
        members = all(rejected);
        for (int index = 0; index <= total - required; index++) act(rejected, members.get(index).getAssignee(), "REJECT", 200);
        assertThat(application(rejected).path("status").asText()).isEqualTo("REJECTED");
        assertThat(all(rejected)).isEmpty();
    }

    @Test
    void anyOneModeCanAlsoWaitForTheOthersAfterARejection() throws Exception {
        String id = submit(chain(Map.of("assigneeRule", "role:FINANCE", "approvalMode", "ANY", "rejectionPolicy", "VOTE")));
        act(id, "admin", "REJECT", 200);
        assertThat(application(id).path("status").asText()).isEqualTo("IN_APPROVAL");
        act(id, "finance", "APPROVE", 200);
        assertThat(application(id).path("status").asText()).isEqualTo("APPROVED");
        String legacy = submit(chain(Map.of("assigneeRule", "role:FINANCE", "approvalMode", "ANY")));
        act(legacy, "admin", "REJECT", 200);
        assertThat(application(legacy).path("status").asText()).isEqualTo("REJECTED");
    }

    @SafeVarargs
    private static Graph chain(Map<String, String>... approvals) {
        var nodes = new ArrayList<Node>(); var edges = new ArrayList<Edge>();
        nodes.add(node("start", NodeType.START, Map.of()));
        String previous = "start";
        for (int index = 1; index <= approvals.length; index++) {
            nodes.add(new Node("n" + index, "节点" + index, NodeType.USER_TASK, approvals[index - 1]));
            edges.add(edge(previous, "n" + index)); previous = "n" + index;
        }
        nodes.add(node("end", NodeType.END, Map.of())); edges.add(edge(previous, "end"));
        return new Graph(nodes, edges);
    }
    private static Node node(String id, NodeType type, Map<String, String> properties) { return new Node(id, id, type, properties); }
    private static Edge edge(String source, String target) { return new Edge(source + "_" + target, source, target, ""); }

    private String submit(Graph graph) throws Exception {
        String key = "routing-" + UUID.randomUUID();
        var draft = definitions.create("demo", key, "审批路径", graph);
        definitions.publish(new Actor("demo", "admin", Set.of("ADMIN")), draft.id(), draft.revision(), "发布");
        String id = post("/applications", "employee", Map.of("businessNo", UUID.randomUUID().toString(), "processKey", key, "definitionVersion", 1,
                "title", "路径验证", "payload", Map.of("amount", 1)), 201).path("id").asText();
        post("/applications/" + id + "/submit", "employee", Map.of("expectedVersion", 1), 200);
        return id;
    }
    private void act(String id, String user, String action, int status) throws Exception {
        Task task = all(id).stream().filter(item -> user.equals(item.getAssignee())).findFirst().orElseGet(() -> all(id).get(0));
        action(task, user, action, id, status);
    }
    private JsonNode action(Task task, String user, String action, String id, int status) throws Exception {
        return post("/tasks/" + task.getId() + "/actions", user, Map.of("action", action, "comment", "处理意见", "expectedVersion", version(id)), status);
    }
    private JsonNode write(Task task, String operation, String user, Object body, int status) throws Exception {
        return post("/tasks/" + task.getId() + "/" + operation, user, body, status);
    }
    private JsonNode options(Task task, String user) throws Exception { return get("/tasks/" + task.getId() + "/routing", user, 200); }
    private List<Task> all(String id) {
        return tasks.createTaskQuery().processVariableValueEquals("applicationId", id).orderByTaskAssignee().asc().list();
    }
    private Task task(String id) { assertThat(all(id)).hasSize(1); return all(id).get(0); }
    private Task assigned(String id, String user) { return all(id).stream().filter(item -> user.equals(item.getAssignee())).findFirst().orElseThrow(); }
    private JsonNode application(String id) throws Exception { return get("/applications/" + id, "employee", 200); }
    private long version(String id) throws Exception { return application(id).path("version").asLong(); }
    private static String code(JsonNode error) { return error.path("code").asText(); }
    private String token(String user) { return auth.login("demo", user, "demo").token(); }
    private JsonNode post(String path, String user, Object body, int status) throws Exception {
        return json.read(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1" + path)
                .header("Idempotency-Key", UUID.randomUUID().toString()).header("Authorization", "Bearer " + token(user))
                .contentType(MediaType.APPLICATION_JSON).content(json.write(body))).andExpect(status().is(status)).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }
    private JsonNode get(String path, String user, int status) throws Exception {
        return json.read(mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1" + path)
                .header("Authorization", "Bearer " + token(user))).andExpect(status().is(status)).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }
}
