package io.agentflow.auth;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.common.JsonUtil;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 会话续期通过真实令牌交换验证：同一账号延长登录并采用最新角色，异常时原会话仍按原到期时间结束。
 * @author owlzhangfq@gmail.com
 */
@SpringBootTest(properties = {"spring.datasource.url=jdbc:h2:mem:oidc-refresh;DB_CLOSE_DELAY=-1",
        "agentflow.auth.demo-enabled=false", "agentflow.auth.oidc.enabled=true", "agentflow.auth.refresh.enabled=true",
        "agentflow.auth.oidc.client-id=platform", "agentflow.auth.oidc.client-secret=fixture-secret",
        "agentflow.auth.oidc.tenant-claim=tenant", "agentflow.auth.oidc.roles-claim=roles",
        "agentflow.auth.oidc.tenant-mappings.external=tenant-a",
        "agentflow.auth.oidc.role-mappings.staff[0]=EMPLOYEE", "agentflow.auth.oidc.role-mappings.reviewers[0]=APPROVER",
        "agentflow.auth.oidc.allow-insecure-loopback=true", "agentflow.web.allowed-origin=http://localhost"})
@AutoConfigureMockMvc
class OidcSessionRefreshIntegrationTest {
    private static final OidcTestProvider provider = new OidcTestProvider();
    @Autowired MockMvc mvc;
    @Autowired JsonUtil json;

    @DynamicPropertySource
    static void issuer(DynamicPropertyRegistry registry) { registry.add("agentflow.auth.oidc.issuer", provider::issuer); }
    @AfterAll static void closeProvider() { provider.close(); }
    @BeforeEach void reset() {
        provider.refreshMode = "valid"; provider.subject = "employee-42"; provider.roles = List.of("staff"); provider.lifetimeSeconds = 60; provider.sessionId = "sid-1";
    }

    @Test
    void aSessionCloseToExpiryIsExtendedForTheSamePersonWithTheLatestRoles() throws Exception {
        var session = login();
        provider.lifetimeSeconds = 1800; provider.roles = List.of("staff", "reviewers");
        int before = provider.refreshes;
        var renewed = body(refresh(session).andExpect(status().isOk()));
        assertThat(Instant.parse(renewed.path("expiresAt").asText())).isAfter(Instant.now().plusSeconds(1700));
        assertThat(renewed.path("actor").path("userId").asText()).isEqualTo("employee-42");
        assertThat(renewed.toString()).doesNotContain("fixture-refresh", "idToken");
        assertThat(body(mvc.perform(get("/api/v1/auth/me").session(session)).andExpect(status().isOk())).path("actor").path("roles").toString())
                .contains("EMPLOYEE", "APPROVER");
        // 仍远离到期时不再消费刷新令牌，多个标签重复请求结果一致。
        assertThat(body(refresh(session).andExpect(status().isOk())).path("expiresAt")).isEqualTo(renewed.path("expiresAt"));
        assertThat(provider.refreshes).isEqualTo(before + 1);
    }

    @Test
    void rotatedRefreshTokensAreCarriedToTheNextRefresh() throws Exception {
        var session = login(); int before = provider.refreshes;
        refresh(session).andExpect(status().isOk());
        refresh(session).andExpect(status().isOk());
        assertThat(provider.refreshes).isEqualTo(before + 2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"subject", "signature", "revoked"})
    void aRejectedRefreshKeepsTheCurrentIdentityUntilItsOriginalExpiry(String mode) throws Exception {
        var session = login(); provider.refreshMode = mode;
        refresh(session).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SESSION_REFRESH_UNAVAILABLE"));
        mvc.perform(get("/api/v1/auth/me").session(session)).andExpect(status().isOk()).andExpect(jsonPath("actor.userId").value("employee-42"));
    }

    @Test
    void aDifferentProviderSessionIsNotAcceptedBecauseLogoutCouldNoLongerReachIt() throws Exception {
        var session = login(); provider.sessionId = "sid-2";
        refresh(session).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SESSION_REFRESH_UNAVAILABLE"));
    }

    @Test
    void removingEveryMappedRoleStopsTheRefresh() throws Exception {
        var session = login(); provider.roles = List.of("unmapped");
        refresh(session).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SESSION_REFRESH_UNAVAILABLE"));
    }

    @Test
    void aProviderOutageCanBeRetriedWithTheSameRefreshToken() throws Exception {
        var session = login(); provider.refreshMode = "outage";
        refresh(session).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("AUTHENTICATION_UNAVAILABLE"));
        provider.refreshMode = "valid";
        refresh(session).andExpect(status().isOk());
    }

    @Test
    void refreshNeedsCsrfAndTheAccountShownOnThePage() throws Exception {
        var session = login();
        mvc.perform(post(OidcSessionRefresher.PATH).session(session)).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
        mvc.perform(post(OidcSessionRefresher.PATH).session(session).header("X-CSRF-TOKEN", options(session).path("csrfToken").asText())
                .header("X-AgentFlow-Actor", identity("someone-else"))).andExpect(status().isUnauthorized());
    }

    private ResultActions refresh(MockHttpSession session) throws Exception {
        return mvc.perform(post(OidcSessionRefresher.PATH).session(session).header("X-CSRF-TOKEN", options(session).path("csrfToken").asText())
                .header("X-AgentFlow-Actor", identity("employee-42")));
    }
    private static String identity(String user) { return URLEncoder.encode("[\"tenant-a\",\"" + user + "\"]", StandardCharsets.UTF_8); }
    private JsonNode options(MockHttpSession session) throws Exception {
        var options = body(mvc.perform(get("/api/v1/auth/options").session(session)).andExpect(status().isOk()));
        assertThat(options.path("sessionRefreshUrl").asText()).isEqualTo(OidcSessionRefresher.PATH);
        return options;
    }
    private JsonNode body(ResultActions result) throws Exception { return json.read(result.andReturn().getResponse().getContentAsString(), JsonNode.class); }
    private MockHttpSession login() throws Exception {
        var started = mvc.perform(get("/api/v1/auth/oidc/authorize/enterprise")).andExpect(status().is3xxRedirection()).andReturn();
        var response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create(started.getResponse().getRedirectedUrl())).GET().build(), HttpResponse.BodyHandlers.discarding());
        var callback = URI.create(response.headers().firstValue("location").orElseThrow());
        return (MockHttpSession) mvc.perform(get(callback).session((MockHttpSession) started.getRequest().getSession(false)))
                .andExpect(redirectedUrl("http://localhost/")).andReturn().getRequest().getSession(false);
    }
}
