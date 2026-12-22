package io.agentflow.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;

/**
 * 平台只使用登录身份，不代用户调用身份服务 API，因此不持久化访问令牌或刷新令牌。
 * @author owlzhangfq@gmail.com
 */
final class DiscardingAuthorizedClientRepository implements OAuth2AuthorizedClientRepository {
    private final boolean refreshEnabled;

    /** 只有部署明确启用续期时才把刷新令牌留在服务端会话。 */
    DiscardingAuthorizedClientRepository(boolean refreshEnabled) { this.refreshEnabled = refreshEnabled; }

    @Override
    public <T extends OAuth2AuthorizedClient> T loadAuthorizedClient(String registrationId,
            Authentication principal, HttpServletRequest request) { return null; }

    @Override
    public void saveAuthorizedClient(OAuth2AuthorizedClient client, Authentication principal,
            HttpServletRequest request, HttpServletResponse response) {
        if (refreshEnabled) OidcSessionRefresher.remember(request, client.getRefreshToken());
    }

    @Override
    public void removeAuthorizedClient(String registrationId, Authentication principal,
            HttpServletRequest request, HttpServletResponse response) { }
}
