package io.agentflow.auth;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.common.Actor;
import io.agentflow.common.JsonUtil;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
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
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;

/**
 * 本地账号的入口声明、角色变更后的会话失效、多因素绑定与本人操作边界。
 * @author owlzhangfq@gmail.com
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:local-account-security;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "agentflow.auth.demo-enabled=false"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class LocalAccountSecurityIntegrationTest {
    private static final String PASSWORD = "SecurePass2026!";
    @Autowired MockMvc mvc;
    @Autowired JsonUtil json;
    @MockitoSpyBean AuthService auth;
    private String tenant;
    private String admin;

    @BeforeEach
    void setup() {
        tenant = "local-" + UUID.randomUUID(); admin = external("boss", "ADMIN", "EMPLOYEE");
    }

    @Test
    void demotionEndsSessionsThatStillCarryTheOldRoles() throws Exception {
        String id = create("carol", "ADMIN", "EMPLOYEE").path("id").asText(); String token = login("carol", null);
        assertThat(call("GET", "/auth/local-users", token, null).getStatus()).isEqualTo(200);
        assertThat(call("PATCH", "/auth/local-users/" + id, admin, Map.of("enabled", true, "roles", List.of("EMPLOYEE"), "expectedVersion", 1)).getStatus()).isEqualTo(200);
        assertThat(call("GET", "/auth/local-users", token, null).getStatus()).isEqualTo(401);
        assertThat(call("GET", "/auth/local-users", login("carol", null), null).getStatus()).isEqualTo(403);
        // 角色没有变化时不打断正在使用的会话。
        String current = login("carol", null);
        call("PATCH", "/auth/local-users/" + id, admin, Map.of("enabled", true, "roles", List.of("EMPLOYEE"), "expectedVersion", 2));
        assertThat(call("GET", "/auth/me", current, null).getStatus()).isEqualTo(200);
    }

    @Test
    void enrollingAgainCannotRemoveAnEnabledSecondFactor() throws Exception {
        create("dave", "EMPLOYEE"); String token = login("dave", null); String secret = enable(token);
        assertThat(code(call("POST", "/auth/local/mfa/enroll", token, null), 409)).isEqualTo("MFA_ALREADY_ENABLED");
        assertThat(code(call("POST", "/auth/local/login", null, credentials("dave", PASSWORD, null)), 401)).isEqualTo("MFA_CODE_REQUIRED");
        assertThat(code(call("POST", "/auth/local/mfa/disable", token, Map.of("currentPassword", "WrongPass0000!", "totpCode", now(secret))), 401)).isEqualTo("CURRENT_PASSWORD_INCORRECT");
        assertThat(call("POST", "/auth/local/mfa/disable", token, Map.of("currentPassword", PASSWORD, "totpCode", now(secret))).getStatus()).isEqualTo(200);
        assertThat(login("dave", null)).isNotBlank();
    }

    @Test
    void otherSignInMethodsCannotOperateALocalAccountWithTheSameName() throws Exception {
        create("erin", "EMPLOYEE"); String other = external("erin", "EMPLOYEE");
        assertThat(code(call("POST", "/auth/local/mfa/enroll", other, null), 403)).isEqualTo("LOCAL_ACCOUNT_REQUIRED");
        assertThat(code(call("POST", "/auth/local/password", other, Map.of("currentPassword", PASSWORD, "newPassword", "AnotherPass2026!")), 403)).isEqualTo("LOCAL_ACCOUNT_REQUIRED");
        assertThat(read(call("GET", "/auth/local/account", other, null)).path("local").asBoolean()).isFalse();
        var own = read(call("GET", "/auth/local/account", login("erin", null), null));
        assertThat(own.path("local").asBoolean()).isTrue(); assertThat(own.path("account").path("mfaEnabled").asBoolean()).isFalse();
        assertThat(own.toString()).doesNotContain("secret", "hash");
    }

    @Test
    void guessingTheSecondFactorLocksTheAccountButAskingForItDoesNot() throws Exception {
        create("frank", "EMPLOYEE"); String secret = enable(login("frank", null));
        for (int index = 0; index < 6; index++) assertThat(code(call("POST", "/auth/local/login", null, credentials("frank", PASSWORD, null)), 401)).isEqualTo("MFA_CODE_REQUIRED");
        String wrong = now(secret).equals("000000") ? "111111" : "000000";
        for (int index = 0; index < 4; index++) assertThat(code(call("POST", "/auth/local/login", null, credentials("frank", PASSWORD, wrong)), 401)).isEqualTo("MFA_CODE_INVALID");
        assertThat(code(call("POST", "/auth/local/login", null, credentials("frank", PASSWORD, wrong)), 429)).isEqualTo("ACCOUNT_LOCKED");
        assertThat(code(call("POST", "/auth/local/login", null, credentials("frank", PASSWORD, now(secret))), 429)).isEqualTo("ACCOUNT_LOCKED");
    }

    @Test
    void administratorsCannotLockThemselvesOut() throws Exception {
        String id = create("grace", "ADMIN").path("id").asText(); String token = login("grace", null);
        assertThat(code(call("PATCH", "/auth/local-users/" + id, token, Map.of("enabled", false, "roles", List.of("ADMIN"), "expectedVersion", 1)), 422)).isEqualTo("LOCAL_ACCOUNT_SELF_RESTRICTION");
        assertThat(code(call("PATCH", "/auth/local-users/" + id, token, Map.of("enabled", true, "roles", List.of("EMPLOYEE"), "expectedVersion", 1)), 422)).isEqualTo("LOCAL_ACCOUNT_SELF_RESTRICTION");
        assertThat(call("GET", "/auth/me", token, null).getStatus()).isEqualTo(200);
    }

    @Test
    void theLocalEntryIsAnnouncedWhenAnEnabledAccountExists() throws Exception {
        create("heidi", "EMPLOYEE");
        var options = read(call("GET", "/auth/options", null, null));
        assertThat(options.path("mode").asText()).isEqualTo("UNCONFIGURED"); assertThat(options.path("localLogin").asBoolean()).isTrue();
    }

    private String external(String user, String... roles) {
        String token = "external-" + UUID.randomUUID(); doReturn(new Actor(tenant, user, Set.of(roles))).when(auth).authenticate(token); return token;
    }
    private JsonNode create(String user, String... roles) throws Exception {
        var response = call("POST", "/auth/local-users", admin, Map.of("username", user, "displayName", user, "password", PASSWORD, "roles", List.of(roles)));
        assertThat(response.getStatus()).isEqualTo(201); return read(response);
    }
    private String enable(String token) throws Exception {
        String secret = read(call("POST", "/auth/local/mfa/enroll", token, null)).path("secret").asText();
        assertThat(call("POST", "/auth/local/mfa/enable", token, Map.of("totpCode", now(secret))).getStatus()).isEqualTo(200); return secret;
    }
    private static String now(String secret) { return TotpAuthenticator.codeAt(secret, Instant.now()); }
    private Map<String, Object> credentials(String user, String password, String totp) {
        var value = new HashMap<String, Object>(Map.of("tenantId", tenant, "username", user, "password", password)); if (totp != null) value.put("totpCode", totp); return value;
    }
    private String login(String user, String totp) throws Exception {
        var response = call("POST", "/auth/local/login", null, credentials(user, PASSWORD, totp)); assertThat(response.getStatus()).isEqualTo(200); return read(response).path("token").asText();
    }
    private String code(MockHttpServletResponse response, int status) throws Exception { assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status); return read(response).path("code").asText(); }
    private JsonNode read(MockHttpServletResponse response) throws Exception { return json.read(response.getContentAsString(StandardCharsets.UTF_8), JsonNode.class); }
    private MockHttpServletResponse call(String method, String path, String token, Object body) throws Exception {
        var request = MockMvcRequestBuilders.request(org.springframework.http.HttpMethod.valueOf(method), "/api/v1" + path).header("Idempotency-Key", UUID.randomUUID().toString());
        if (token != null) request.header("Authorization", "Bearer " + token);
        if (body != null) request.contentType(MediaType.APPLICATION_JSON).content(json.write(body));
        return mvc.perform(request).andReturn().getResponse();
    }
}
