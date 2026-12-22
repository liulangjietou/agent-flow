package io.agentflow.definition;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.auth.AuthService;
import io.agentflow.common.Actor;
import io.agentflow.common.JsonUtil;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static io.agentflow.definition.DefinitionModels.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 发起范围同时约束目录、新建和首次提交，不影响已经开始的申请。
 * @author owlzhangfq@gmail.com
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:start-scope;DB_CLOSE_DELAY=-1", "agentflow.auth.demo-enabled=true"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class DefinitionStartScopeIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired AuthService auth;
    @Autowired JsonUtil json;
    @Autowired DefinitionApplicationService definitions;

    @Test
    void scopeHidesAndRejectsOutsidersAndCanBeOpenedAgain() throws Exception {
        String key = "scope-" + UUID.randomUUID(), id = published(key);
        assertThat(read(scope(id), "admin", 200).path("revision").asInt()).isZero();
        assertThat(keys("/process-definitions/search?q=" + key, "alice")).containsExactly(key);

        change(id, 0, List.of("role:FINANCE", "user:bob"), 200);
        assertThat(keys("/process-definitions/search?q=" + key, "alice")).isEmpty();
        assertThat(keys("/process-definitions/search?q=" + key, "bob")).containsExactly(key);
        assertThat(keys("/process-definitions/search?q=" + key, "finance")).containsExactly(key);
        assertThat(read("/process-definitions", "alice", 200).findValuesAsText("key")).doesNotContain(key);
        assertThat(create(key, "alice", 403).path("code").asText()).isEqualTo("START_SCOPE_DENIED");
        create(key, "bob", 201);
        create(key, "finance", 201);

        var opened = change(id, 1, List.of(), 200);
        assertThat(opened.path("revision").asInt()).isEqualTo(2);
        assertThat(opened.path("history")).hasSize(2);
        create(key, "alice", 201);
    }

    @Test
    void administratorKeepsTheFullCatalogButIsFilteredWhenStarting() throws Exception {
        String key = "scope-" + UUID.randomUUID(), id = published(key);
        change(id, 0, List.of("user:bob"), 200);
        assertThat(keys("/process-definitions/search?q=" + key, "admin")).containsExactly(key);
        assertThat(keys("/process-definitions/search?startable=true&q=" + key, "admin")).isEmpty();
        assertThat(create(key, "admin", 403).path("code").asText()).isEqualTo("START_SCOPE_DENIED");
        read("/process-definitions/search?startable=false", "admin", 400);
    }

    @Test
    void draftsAreCheckedAgainButStartedApplicationsCanBeResubmitted() throws Exception {
        String key = "scope-" + UUID.randomUUID(), definition = published(key);
        String started = create(key, "alice", 201).path("id").asText(), draft = create(key, "alice", 201).path("id").asText();
        write("/applications/" + started + "/submit", "alice", Map.of("expectedVersion", 1), 200);
        write("/applications/" + started + "/withdraw", "alice", Map.of("expectedVersion", 2), 200);
        change(definition, 0, List.of("user:bob"), 200);
        assertThat(write("/applications/" + draft + "/submit", "alice", Map.of("expectedVersion", 1), 403).path("code").asText()).isEqualTo("START_SCOPE_DENIED");
        write("/applications/" + started + "/submit", "alice", Map.of("expectedVersion", 3), 200);
    }

    @Test
    void onlyAdministratorsChangeTheScopeWithCurrentRevisionAndKnownRules() throws Exception {
        String key = "scope-" + UUID.randomUUID(), id = published(key);
        read(scope(id), "alice", 403);
        write(scope(id), "alice", Map.of("expectedRevision", 0, "rules", List.of(), "reason", "越权"), 403);
        assertThat(change(id, 0, List.of("user:nobody"), 422).path("code").asText()).isEqualTo("INVALID_START_SCOPE");
        assertThat(change(id, 0, List.of("role:ORG_SUPERVISOR_1"), 422).path("code").asText()).isEqualTo("INVALID_START_SCOPE");
        assertThat(write(scope(id), "admin", Map.of("expectedRevision", 0, "rules", List.of(), "reason", " "), 422).path("code").asText()).isEqualTo("INVALID_START_SCOPE");
        change(id, 0, List.of("user:bob"), 200);
        assertThat(change(id, 0, List.of(), 409).path("code").asText()).isEqualTo("CONCURRENCY_CONFLICT");
    }

    private String published(String key) {
        var graph = new Graph(List.of(new Node("start", "开始", NodeType.START, Map.of()), new Node("review", "审批", NodeType.USER_TASK, Map.of("assigneeRule", "user:manager")),
                new Node("end", "结束", NodeType.END, Map.of())), List.of(new Edge("first", "start", "review", ""), new Edge("last", "review", "end", "")));
        var definition = definitions.create("demo", key, "发起范围", graph, null, null);
        definitions.publish(new Actor("demo", "admin", Set.of("ADMIN")), definition.id(), 0, "首次发布");
        return definition.id().toString();
    }
    private String scope(String id) { return "/process-definitions/" + id + "/start-scope"; }
    private JsonNode change(String id, int revision, List<String> rules, int expected) throws Exception {
        return write(scope(id), "admin", Map.of("expectedRevision", revision, "rules", rules, "reason", "调整发起人员"), expected);
    }
    private JsonNode create(String key, String user, int expected) throws Exception {
        return write("/applications", user, Map.of("businessNo", UUID.randomUUID().toString(), "processKey", key, "definitionVersion", 1, "title", "发起范围", "payload", Map.of("amount", 1)), expected);
    }
    private List<String> keys(String path, String user) throws Exception { return read(path, user, 200).path("items").findValuesAsText("key"); }
    private JsonNode write(String path, String user, Object body, int expected) throws Exception {
        return json.read(mvc.perform(post("/api/v1" + path).header("Idempotency-Key", UUID.randomUUID().toString()).header("Authorization", token(user))
                .contentType(MediaType.APPLICATION_JSON).content(json.write(body))).andExpect(status().is(expected)).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }
    private JsonNode read(String path, String user, int expected) throws Exception {
        return json.read(mvc.perform(get("/api/v1" + path).header("Authorization", token(user))).andExpect(status().is(expected)).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }
    private String token(String user) { return "Bearer " + auth.login("demo", user, "demo").token(); }
}
