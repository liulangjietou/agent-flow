package io.agentflow.approval;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.auth.AuthService;
import io.agentflow.common.Actor;
import io.agentflow.common.JsonUtil;
import io.agentflow.definition.DefinitionApplicationService;
import io.agentflow.form.FormSchema;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static io.agentflow.definition.DefinitionModels.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 申请人催办和删除草稿的权限、限频、清理范围与审计。
 * @author owlzhangfq@gmail.com
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:applicant-actions;DB_CLOSE_DELAY=-1", "agentflow.auth.demo-enabled=true"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class ApplicantActionsIntegrationTest {
    static final Path DIRECTORY = Path.of(System.getProperty("java.io.tmpdir"), "agentflow-applicant-actions-" + UUID.randomUUID());
    @Autowired MockMvc mvc;
    @Autowired AuthService auth;
    @Autowired JsonUtil json;
    @Autowired DefinitionApplicationService definitions;
    @Autowired JdbcTemplate jdbc;

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry registry) { registry.add("agentflow.attachments.directory", DIRECTORY::toString); }

    @Test
    void urgingRemindsEveryCurrentHandlerOnceWithoutTouchingTheApplication() throws Exception {
        String id = submitted("role:FINANCE");
        var receipt = write("/applications/" + id + "/urge", "alice", Map.of("comment", " 周五到期 "), 200);
        assertThat(receipt.path("recipients").asInt()).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT recipient_id FROM notification_inbox WHERE application_id=? AND kind='TASK_URGED' ORDER BY recipient_id", String.class, id))
                .containsExactly("admin", "finance");
        assertThat(jdbc.queryForList("SELECT DISTINCT content FROM notification_inbox WHERE application_id=? AND kind='TASK_URGED'", String.class, id))
                .containsExactly("申请人留言：周五到期");
        assertThat(read("/applications/" + id, "alice", 200).path("version").asInt()).isEqualTo(2);
        assertThat(audits(id, "URGE")).isEqualTo(1);

        // 间隔内再次催办不产生新的消息和审计；间隔过后可以再次提醒。
        assertThat(write("/applications/" + id + "/urge", "alice", Map.of(), 429).path("code").asText()).isEqualTo("URGE_TOO_FREQUENT");
        assertThat(audits(id, "URGE")).isEqualTo(1);
        jdbc.update("UPDATE audit_event SET occurred_at=DATEADD('HOUR',-2,occurred_at) WHERE application_id=? AND action='URGE'", id);
        write("/applications/" + id + "/urge", "alice", Map.of(), 200);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM notification_inbox WHERE application_id=? AND kind='TASK_URGED'", Integer.class, id)).isEqualTo(4);
    }

    @Test
    void urgingIsLimitedToTheApplicantOfARunningRound() throws Exception {
        String id = submitted("user:manager");
        assertThat(write("/applications/" + id + "/urge", "manager", Map.of(), 403).path("code").asText()).isEqualTo("FORBIDDEN");
        write("/applications/" + id + "/rounds/1/runtime/pause", "admin", Map.of("expectedVersion", 2, "reason", "核对"), 200);
        assertThat(write("/applications/" + id + "/urge", "alice", Map.of(), 409).path("code").asText()).isEqualTo("INSTANCE_PAUSED");
        assertThat(audits(id, "URGE")).isZero();
        write("/applications/" + id + "/urge", "alice", Map.of("comment", "长".repeat(201)), 400);
        String draft = draft("user:manager", UUID.randomUUID().toString());
        assertThat(write("/applications/" + draft + "/urge", "alice", Map.of(), 422).path("code").asText()).isEqualTo("DOMAIN_RULE_VIOLATION");
    }

    @Test
    void deletingADraftRemovesItsContentAndReleasesTheBusinessNumber() throws Exception {
        String number = "draft-" + UUID.randomUUID();
        String id = draft("user:manager", number);
        byte[] bytes = "合同正文".getBytes(StandardCharsets.UTF_8);
        String file = write("/applications/" + id + "/attachments", "alice", Map.of("expectedVersion", 1, "fieldPath", "file", "filename", "合同.txt", "size", bytes.length,
                "sha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))), 201).path("id").asText();
        mvc.perform(put("/api/v1/applications/" + id + "/attachments/" + file + "/content").header("Authorization", token("alice")).header("X-Application-Version", "1")
                .contentType(MediaType.APPLICATION_OCTET_STREAM).content(bytes)).andExpect(status().is2xxSuccessful());
        Path stored = DIRECTORY.resolve(file + ".bin");
        assertThat(stored).exists();

        assertThat(write("/applications/" + id + "/delete", "alice", Map.of("expectedVersion", 9), 409).path("code").asText()).isEqualTo("CONCURRENCY_CONFLICT");
        assertThat(stored).exists();
        assertThat(write("/applications/" + id + "/delete", "alice", Map.of("expectedVersion", 1), 200).path("businessNo").asText()).isEqualTo(number);

        read("/applications/" + id, "alice", 404);
        assertThat(stored).doesNotExist();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM approval_attachment WHERE application_id=?", Integer.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT payload_json FROM audit_event WHERE application_id=? AND action='DELETE'", String.class, id)).contains(number);
        assertThat(draft("user:manager", number)).isNotEqualTo(id);
    }

    @Test
    void submittedOrForeignApplicationsCannotBeDeleted() throws Exception {
        String id = submitted("user:manager");
        assertThat(write("/applications/" + id + "/delete", "alice", Map.of("expectedVersion", 2), 422).path("code").asText()).isEqualTo("DOMAIN_RULE_VIOLATION");
        write("/applications/" + id + "/withdraw", "alice", Map.of("expectedVersion", 2), 200);
        assertThat(write("/applications/" + id + "/delete", "alice", Map.of("expectedVersion", 3), 422).path("code").asText()).isEqualTo("DOMAIN_RULE_VIOLATION");
        String draft = draft("user:manager", UUID.randomUUID().toString());
        write("/applications/" + draft + "/delete", "bob", Map.of("expectedVersion", 1), 404);
        assertThat(write("/applications/" + draft + "/delete", "admin", Map.of("expectedVersion", 1), 403).path("code").asText()).isEqualTo("FORBIDDEN");
        assertThat(audits(draft, "DELETE")).isZero();
    }

    private String submitted(String rule) throws Exception {
        String id = draft(rule, UUID.randomUUID().toString());
        write("/applications/" + id + "/submit", "alice", Map.of("expectedVersion", 1), 200);
        return id;
    }
    private String draft(String rule, String number) throws Exception {
        String key = "applicant-" + UUID.randomUUID();
        var graph = new Graph(List.of(new Node("start", "开始", NodeType.START, Map.of()), new Node("review", "审批", NodeType.USER_TASK, Map.of("assigneeRule", rule)),
                new Node("end", "结束", NodeType.END, Map.of())), List.of(new Edge("first", "start", "review", ""), new Edge("last", "review", "end", "")));
        var file = new FormSchema.Field("file", "附件", FormSchema.FieldType.ATTACHMENT, false, null, null, null, null, null);
        var definition = definitions.create("demo", key, "申请人操作", graph, new FormSchema(1, List.of(file)), null);
        definitions.publish(new Actor("demo", "admin", Set.of("ADMIN")), definition.id(), 0, "首次发布");
        return write("/applications", "alice", Map.of("businessNo", number, "processKey", key, "definitionVersion", 1, "title", "申请人操作", "payload", Map.of()), 201)
                .path("id").asText();
    }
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
    private int audits(String id, String action) { return jdbc.queryForObject("SELECT COUNT(*) FROM audit_event WHERE application_id=? AND action=?", Integer.class, id, action); }
}
