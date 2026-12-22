package io.agentflow.auth;

import io.agentflow.common.Actor;
import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.FormHttpMessageConverter;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.endpoint.OAuth2RefreshTokenGrantRequest;
import org.springframework.security.oauth2.client.endpoint.RestClientRefreshTokenTokenResponseClient;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.client.oidc.authentication.OidcIdTokenDecoderFactory;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.endpoint.OidcParameterNames;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.WebUtils;

/**
 * 企业会话续期：在 ID Token 到期前向身份源换取新令牌，重新核对身份并按最新角色更新当前会话。
 * 刷新令牌只留在服务端会话，不返回浏览器，也不写日志。
 * @author owlzhangfq@gmail.com
 */
@Component
@ConditionalOnProperty(name = "agentflow.auth.refresh.enabled", havingValue = "true")
public class OidcSessionRefresher {
    public static final String PATH = "/api/v1/auth/session/refresh";
    static final String REFRESH_TOKEN = OidcSessionRefresher.class.getName() + ".refreshToken";
    /** 剩余时间更长时直接返回当前到期时间，多个标签同时请求也不会重复消费刷新令牌。 */
    static final Duration REFRESH_WINDOW = Duration.ofMinutes(2);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(10);
    private static final String SESSION_ID_CLAIM = "sid";
    /** 协议对象要求访问令牌非空；平台不保存也不发送访问令牌。 */
    private static final OAuth2AccessToken UNUSED_ACCESS_TOKEN = new OAuth2AccessToken(
            OAuth2AccessToken.TokenType.BEARER, "not-retained", null, null);
    private static final Logger LOG = LoggerFactory.getLogger(OidcSessionRefresher.class);
    private final ClientRegistration registration;
    private final OidcActorMapper actors;
    private final ObjectProvider<OidcLogoutScopes> logoutScopes;
    private final JwtDecoder decoder;
    private final RestClientRefreshTokenTokenResponseClient tokens = new RestClientRefreshTokenTokenResponseClient();

    /** 仅在企业登录启用时可用；缺少身份源配置时启动失败，不静默关闭续期。 */
    public OidcSessionRefresher(OidcProperties properties, ObjectProvider<ClientRegistrationRepository> clients,
                                ObjectProvider<OidcLogoutScopes> logoutScopes) {
        if (!properties.enabled()) throw new IllegalArgumentException("Session refresh requires enterprise OIDC");
        this.registration = clients.getObject().findByRegistrationId(OidcClientConfiguration.REGISTRATION_ID);
        this.actors = new OidcActorMapper(properties);
        this.logoutScopes = logoutScopes;
        this.decoder = new OidcIdTokenDecoderFactory().createDecoder(registration);
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER).build());
        factory.setReadTimeout(READ_TIMEOUT);
        tokens.setRestClient(RestClient.builder().requestFactory(factory).messageConverters(converters -> {
            converters.clear();
            converters.addAll(List.of(new FormHttpMessageConverter(), new OAuth2AccessTokenResponseHttpMessageConverter()));
        }).defaultStatusHandler(new OAuth2ErrorResponseErrorHandler()).build());
    }

    /** 登录成功时暂存刷新令牌；身份源没有签发时不影响登录，续期接口会明确返回不可用。 */
    static void remember(HttpServletRequest request, OAuth2RefreshToken token) {
        if (token != null) request.getSession().setAttribute(REFRESH_TOKEN, token.getTokenValue());
    }

    /** 续期失败不销毁仍有效的会话；身份、签发方或注销状态不一致时拒绝，由原到期时间兜底。 */
    public SessionView refresh(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session == null || !(SecurityContextHolder.getContext().getAuthentication() instanceof OAuth2AuthenticationToken authentication)
                || !(authentication.getPrincipal() instanceof PlatformOidcUser user)) throw unavailable();
        synchronized (WebUtils.getSessionMutex(session)) {
            Instant now = Instant.now();
            if (user.getIdToken().getExpiresAt().isAfter(now.plus(REFRESH_WINDOW))) return SessionView.of(user);
            if (!(session.getAttribute(REFRESH_TOKEN) instanceof String refreshToken)) throw unavailable();
            OAuth2AccessTokenResponse response = exchange(session, refreshToken);
            // 轮换式刷新令牌已被消费，后续核对即使失败也不能再使用旧值。
            if (response.getRefreshToken() != null) session.setAttribute(REFRESH_TOKEN, response.getRefreshToken().getTokenValue());
            var renewed = verified(session, user, response, now);
            var context = new SecurityContextImpl(new OAuth2AuthenticationToken(renewed, renewed.getAuthorities(), registration.getRegistrationId()));
            SecurityContextHolder.setContext(context);
            session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, context);
            LOG.info("Enterprise session refreshed, errorCode={}", "NONE");
            return SessionView.of(renewed);
        }
    }

    private OAuth2AccessTokenResponse exchange(HttpSession session, String refreshToken) {
        try {
            return tokens.getTokenResponse(new OAuth2RefreshTokenGrantRequest(registration, UNUSED_ACCESS_TOKEN, new OAuth2RefreshToken(refreshToken, null)));
        } catch (OAuth2AuthorizationException failure) {
            boolean revoked = OAuth2ErrorCodes.INVALID_GRANT.equals(failure.getError().getErrorCode());
            LOG.error("Enterprise session refresh failed, errorCode={}, providerError={}",
                    revoked ? ErrorCode.SESSION_REFRESH_UNAVAILABLE : ErrorCode.AUTHENTICATION_UNAVAILABLE, revoked ? OAuth2ErrorCodes.INVALID_GRANT : "UNAVAILABLE");
            if (!revoked) throw new DomainException(ErrorCode.AUTHENTICATION_UNAVAILABLE, "The identity provider is unavailable; retry later", failure);
            session.removeAttribute(REFRESH_TOKEN);
            throw unavailable();
        }
    }

    private PlatformOidcUser verified(HttpSession session, PlatformOidcUser current, OAuth2AccessTokenResponse response, Instant now) {
        if (!(response.getAdditionalParameters().get(OidcParameterNames.ID_TOKEN) instanceof String value)) throw unavailable();
        try {
            var jwt = decoder.decode(value);
            var token = new OidcIdToken(jwt.getTokenValue(), jwt.getIssuedAt(), jwt.getExpiresAt(), jwt.getClaims());
            Actor actor = actors.map(token, now);
            // 新令牌必须属于同一账号和同一身份源会话，否则后通道注销无法再命中当前登录。
            if (!actor.tenantId().equals(current.tenantId()) || !actor.userId().equals(current.userId())
                    || !Objects.equals(token.getClaims().get(SESSION_ID_CLAIM), current.getClaims().get(SESSION_ID_CLAIM))) throw unavailable();
            var revocations = logoutScopes.getIfAvailable();
            if (revocations != null) revocations.requireActive(token, (Long) session.getAttribute(OidcLogoutScopes.SESSION_ORDER));
            return new PlatformOidcUser(token, actor.tenantId(), actor.userId(), actor.roles());
        } catch (JwtException | OAuth2AuthenticationException rejected) {
            LOG.error("Refreshed identity was rejected, errorCode={}", ErrorCode.SESSION_REFRESH_UNAVAILABLE);
            throw unavailable();
        }
    }

    private static DomainException unavailable() {
        return new DomainException(ErrorCode.SESSION_REFRESH_UNAVAILABLE, "The enterprise session cannot be refreshed; sign in again before it expires");
    }

    /**
     * 续期后的实际身份与到期时间，不包含任何令牌。
     * @author owlzhangfq@gmail.com
     */
    public record SessionView(Actor actor, Instant expiresAt) {
        private static SessionView of(PlatformOidcUser user) { return new SessionView(user.actor(), user.getIdToken().getExpiresAt()); }
    }
}
