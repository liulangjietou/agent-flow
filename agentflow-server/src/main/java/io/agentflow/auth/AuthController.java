package io.agentflow.auth;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import io.agentflow.common.CurrentActor;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import io.agentflow.common.ErrorCode;
import io.agentflow.common.DomainException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;

/**
 * 开发环境认证接口，生产接入 OIDC 后保留同一响应契约。
 * @author owlzhangfq@gmail.com
 */
@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
    private static final Logger LOG = LoggerFactory.getLogger(AuthController.class);
    private final AuthService authService;
    private final CurrentActor currentActor;
    private final OidcProperties oidc;
    private final boolean demoEnabled;
    private final ObjectProvider<ClientRegistrationRepository> clients;
    private final ObjectProvider<OidcSessionRefresher> refresher;
    private final LocalIdentityService localIdentity;

    /** 会话续期与本地身份都按实际启用的组件注入。 */
    public AuthController(AuthService authService, CurrentActor currentActor, OidcProperties oidc,
                          ObjectProvider<ClientRegistrationRepository> clients, ObjectProvider<OidcSessionRefresher> refresher,
                          ObjectProvider<LocalIdentityService> localIdentity,
                          @Value("${agentflow.auth.demo-enabled:false}") boolean demoEnabled) {
        this.authService = authService;
        this.currentActor = currentActor;
        this.oidc = oidc;
        this.demoEnabled = demoEnabled;
        this.clients = clients;
        this.refresher = refresher;
        this.localIdentity = localIdentity.getIfAvailable();
    }

    /** 前端按服务端实际配置展示登录入口；CSRF 令牌只供当前同源会话使用。 */
    @GetMapping("/options")
    public AuthOptions options(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        CsrfToken csrf = oidc.enabled() ? (CsrfToken) request.getAttribute(CsrfToken.class.getName()) : null;
        return new AuthOptions(oidc.enabled() ? "OIDC" : demoEnabled ? "DEMO" : "UNCONFIGURED",
                oidc.enabled() ? OidcClientConfiguration.AUTHORIZATION_BASE + "/" + OidcClientConfiguration.REGISTRATION_ID : null,
                csrf == null ? null : csrf.getHeaderName(), csrf == null ? null : csrf.getToken(),
                csrf == null ? null : csrf.getParameterName(),
                oidc.enabled() && OidcProviderLogoutFilter.available(clients.getIfAvailable()) ? OidcProviderLogoutFilter.PATH : null,
                refresher.getIfAvailable() == null ? null : OidcSessionRefresher.PATH, localLogin());
    }

    /** 企业登录启用后只认企业会话，本地令牌不会被接受，因此不提供本地入口。 */
    private boolean localLogin() {
        if (oidc.enabled() || localIdentity == null) return false;
        try { return localIdentity.available(); }
        catch (DataAccessException unavailable) {
            // 账号存储不可读时本地登录同样不可用，其他入口仍需正常返回。
            LOG.error("Local account availability is unreadable, errorCode={}", "AUTHENTICATION_UNAVAILABLE", unavailable);
            return false;
        }
    }

    /** 登录。 */
    @PostMapping("/login")
    public LoginResponse login(@Valid @RequestBody LoginRequest request) {
        AuthService.LoginResult result = authService.login(request.tenantId(), request.username(), request.password());
        return new LoginResponse(result.token(), result.actor());
    }

    /** 返回当前登录主体。 */
    @GetMapping("/me")
    public AuthService.LoginResult me() {
        return new AuthService.LoginResult(null, currentActor.actor());
    }

    /** 临近到期时续期当前企业会话；未到续期窗口只返回现有到期时间。 */
    @PostMapping("/session/refresh")
    public ResponseEntity<OidcSessionRefresher.SessionView> refresh(HttpServletRequest request) {
        var available = refresher.getIfAvailable();
        if (available == null) throw new DomainException(ErrorCode.SESSION_REFRESH_UNAVAILABLE, "Session refresh is not enabled");
        return ResponseEntity.ok().header("Cache-Control", "no-store").body(available.refresh(request));
    }

    /** 注销。 */
    @PostMapping("/logout")
    public void logout(@RequestHeader("Authorization") String authorization) {
        String rawToken = token(authorization);
        authService.logout(rawToken);
        if (localIdentity != null) localIdentity.revokeSession(rawToken);
    }

    private String token(String authorization) {
        return authorization != null && authorization.startsWith("Bearer ")
                ? authorization.substring(7) : authorization;
    }

    /**
     * 登录请求。
     * @author owlzhangfq@gmail.com
     */
    public record LoginRequest(@NotBlank String tenantId, @NotBlank String username, @NotBlank String password) { }
    /**
     * 登录响应。
     * @author owlzhangfq@gmail.com
     */
    public record LoginResponse(String token, io.agentflow.common.Actor user) { }
    /** 服务端登录模式与当前会话防伪令牌。
     * @author owlzhangfq@gmail.com
     */
    public record AuthOptions(String mode, String loginUrl, String csrfHeader, String csrfToken,
                              String csrfParameter, String providerLogoutUrl, String sessionRefreshUrl, boolean localLogin) { }
}
