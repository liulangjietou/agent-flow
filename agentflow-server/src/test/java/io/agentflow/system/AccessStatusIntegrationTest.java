package io.agentflow.system;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.auth.AuthService;
import io.agentflow.common.Actor;
import io.agentflow.common.JsonUtil;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;

/**
 * 接入状态只由配置、运行开关和真实结果得出，并按租户隔离、不含凭据。
 * @author owlzhangfq@gmail.com
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:access-status;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "agentflow.auth.demo-enabled=false",
        "agentflow.assist.enabled=true", "agentflow.assist.worker-enabled=true", "agentflow.assist.endpoint=https://models.example.com/private/v1/chat", "agentflow.assist.provider-id=local",
        "agentflow.assist.model=model-a", "agentflow.assist.api-key=model-key-value", "agentflow.assist.purposes.invoice-extraction.model=model-b"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class AccessStatusIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired JsonUtil json;
    @Autowired JdbcTemplate jdbc;
    @MockitoSpyBean AuthService auth;
    private String tenant;
    private String admin;

    @BeforeEach
    void setup() { tenant = "access-" + UUID.randomUUID(); admin = token(tenant, "ADMIN"); }

    @Test
    void savedRunningAndVerifiedAreReportedSeparately() throws Exception {
        assertThat(states()).containsEntry("LOCAL_LOGIN", "NOT_CONFIGURED").containsEntry("SECOND_FACTOR", "NOT_CONFIGURED").containsEntry("ENTERPRISE_LOGIN", "NOT_CONFIGURED")
                .containsEntry("AUDIT_RETENTION", "NOT_CONFIGURED").containsEntry("MODEL", "RUNNING").containsEntry("EMAIL", "NOT_CONFIGURED").containsEntry("ENTERPRISE_IM", "NOT_CONFIGURED");

        write("POST", "/auth/local-users", Map.of("username", "carol", "displayName", "Carol", "password", "SecurePass2026!", "roles", List.of("EMPLOYEE")), 201);
        assertThat(states()).containsEntry("LOCAL_LOGIN", "RUNNING");
        write("POST", "/auth/local/login", Map.of("tenantId", tenant, "username", "carol", "password", "SecurePass2026!"), 200);
        write("PUT", "/auth/oidc-providers", Map.of("providerKey", "corp", "displayName", "企业登录", "issuerUri", "https://sso.example.com/main", "clientId", "web", "clientSecret", "provider-secret-value", "enabled", true), 200);
        write("POST", "/operations/audit/retention/run", Map.of("retentionDays", 365), 200);
        // 保存并勾选启用的身份源仍不是当前登录方式；定时归档未启用时手动执行过也不算运行中。
        assertThat(states()).containsEntry("LOCAL_LOGIN", "VERIFIED").containsEntry("ENTERPRISE_LOGIN", "SAVED").containsEntry("AUDIT_RETENTION", "SAVED");
        var report = report(admin);
        assertThat(report.path("activeIssuer").isNull()).isTrue(); assertThat(report.path("savedProviders").asInt()).isOne();
        assertThat(item(report, "LOCAL_LOGIN").path("lastSucceededAt").asText()).isNotBlank();
        assertThat(report.toString()).doesNotContain("provider-secret-value", "model-key-value", "/private/v1", "carol", "sso.example.com");
        assertThat(item(report, "MODEL").path("targets").findValuesAsText("host")).containsOnly("models.example.com");
        assertThat(item(report, "MODEL").path("targets").findValuesAsText("model")).containsExactly("model-a", "model-b");

        assertThat(states(report(token("other-" + UUID.randomUUID(), "ADMIN")))).containsEntry("LOCAL_LOGIN", "NOT_CONFIGURED").containsEntry("ENTERPRISE_LOGIN", "NOT_CONFIGURED");
    }

    @Test
    void modelStateFollowsTheLatestRealCallOfTheConfiguredProvider() throws Exception {
        Instant start = Instant.now().minus(Duration.ofHours(1));
        run(start, "SUCCEEDED", "previous-provider"); assertThat(states()).containsEntry("MODEL", "RUNNING");
        run(start.plusSeconds(10), "SUCCEEDED", "local"); assertThat(states()).containsEntry("MODEL", "VERIFIED");
        // 输入不可用与模型连接无关，不改变结论。
        run(start.plusSeconds(20), "INPUT_UNAVAILABLE", null); assertThat(states()).containsEntry("MODEL", "VERIFIED");
        run(start.plusSeconds(30), "MODEL_TIMEOUT", null); assertThat(states()).containsEntry("MODEL", "FAILED");
        assertThat(item(report(admin), "MODEL").path("lastSucceededAt").asText()).isNotBlank();
    }

    @Test
    void onlyAdministratorsCanReadStatusAndPreviewArchiving() throws Exception {
        String employee = token(tenant, "EMPLOYEE", "APPROVER");
        for (String path : List.of("/operations/access-status", "/operations/audit/retention/preview", "/auth/local-users", "/auth/oidc-providers")) assertThat(status(path, employee)).as(path).isEqualTo(403);
        assertThat(status("/operations/access-status", null)).isEqualTo(401);
    }

    @Test
    void archivePreviewMatchesWhatTheRunMoves() throws Exception {
        for (int days : List.of(400, 390, 100)) event(tenant, days);
        event("other-" + tenant, 400);
        var preview = read("/operations/audit/retention/preview?retentionDays=365", admin);
        assertThat(preview.path("eligibleCount").asInt()).isEqualTo(2); assertThat(preview.path("more").asBoolean()).isFalse();
        assertThat(write("POST", "/operations/audit/retention/run", Map.of("retentionDays", 365), 200).path("archivedCount").asInt()).isEqualTo(2);
        assertThat(read("/operations/audit/retention/preview?retentionDays=365", admin).path("eligibleCount").asInt()).isZero();
        assertThat(status("/operations/audit/retention/preview?retentionDays=7", admin)).isEqualTo(400);
    }

    private void event(String owner, int days) {
        jdbc.update("INSERT INTO audit_event(id,tenant_id,event_id,aggregate_type,aggregate_id,aggregate_version,action,actor_id,payload_json,occurred_at) VALUES(?,?,?,'Application',?,1,'SUBMIT','alice','{}',?)",
                UUID.randomUUID().toString(), owner, UUID.randomUUID().toString(), UUID.randomUUID().toString(), Timestamp.from(Instant.now().minus(Duration.ofDays(days))));
    }
    private void run(Instant at, String outcome, String provider) {
        var state = new java.util.HashMap<String, Object>(Map.of("completedAt", at.toString(), "outcome", outcome)); state.put("providerId", provider);
        jdbc.update("INSERT INTO agent_execution_usage(tenant_id,run_id,kind,owner_id,subject_id,state_json,recorded_at) VALUES(?,?,'SUMMARY','alice',?,?,?)",
                tenant, UUID.randomUUID().toString(), UUID.randomUUID().toString(), json.write(state), Timestamp.from(at));
    }
    private String token(String owner, String... roles) {
        String token = "token-" + UUID.randomUUID(); doReturn(new Actor(owner, "boss", Set.of(roles))).when(auth).authenticate(token); return token;
    }
    private Map<String, String> states() throws Exception { return states(report(admin)); }
    private static Map<String, String> states(JsonNode report) {
        var result = new java.util.LinkedHashMap<String, String>(); report.path("items").forEach(item -> result.put(item.path("capability").asText(), item.path("state").asText())); return result;
    }
    private JsonNode report(String token) throws Exception { return read("/operations/access-status", token); }
    private static JsonNode item(JsonNode report, String capability) {
        for (var item : report.path("items")) if (capability.equals(item.path("capability").asText())) return item;
        throw new AssertionError(capability);
    }
    private int status(String path, String token) throws Exception {
        var request = MockMvcRequestBuilders.get("/api/v1" + path); if (token != null) request.header("Authorization", "Bearer " + token);
        return mvc.perform(request).andReturn().getResponse().getStatus();
    }
    private JsonNode read(String path, String token) throws Exception {
        var response = mvc.perform(MockMvcRequestBuilders.get("/api/v1" + path).header("Authorization", "Bearer " + token)).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200); assertThat(response.getHeader("Cache-Control")).contains("no-store");
        return json.read(response.getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }
    private JsonNode write(String method, String path, Object body, int status) throws Exception {
        var response = mvc.perform(MockMvcRequestBuilders.request(HttpMethod.valueOf(method), "/api/v1" + path).header("Authorization", "Bearer " + admin)
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON).content(json.write(body))).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
        return json.read(response.getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }
}
