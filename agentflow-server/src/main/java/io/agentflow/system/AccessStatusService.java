package io.agentflow.system;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.agent.AssistConfiguration;
import io.agentflow.auth.OidcProperties;
import io.agentflow.auth.PlatformOidcUser;
import io.agentflow.common.Actor;
import io.agentflow.common.DomainException;
import io.agentflow.common.JsonUtil;
import io.agentflow.common.SystemRole;
import io.agentflow.integration.IntegrationReadiness;
import io.agentflow.integration.IntegrationReadiness.State;
import io.agentflow.mybatis.SqlRow;
import io.agentflow.notification.NotificationChannel;
import io.agentflow.system.mapper.AccessStatusMapper;
import java.net.URI;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 汇总登录、归档、模型与通知的接入状态。“联调已验证”只取真实登录、调用和投递留下的记录，不主动探测外部服务。
 * @author owlzhangfq@gmail.com
 */
@Service
public class AccessStatusService {
    /** 全局模型配置在用途列表中的名称。 */
    public static final String DEFAULT_PURPOSE = "default";
    private static final int RECENT_RUNS = 50;
    private static final Set<String> CONNECTION_FAILURES = Set.of("MODEL_TIMEOUT", "MODEL_UNAVAILABLE", "INVALID_MODEL_OUTPUT");
    private final AccessStatusMapper sqlMapper;
    private final SystemDiagnostics diagnostics;
    private final AssistConfiguration assist;
    private final OidcProperties oidc;
    private final JsonUtil json;
    private final boolean retentionEnabled;
    private final int retentionDays;

    /** 各项配置与实际运行的组件读取同一来源。 */
    public AccessStatusService(AccessStatusMapper sqlMapper, SystemDiagnostics diagnostics, AssistConfiguration assist, OidcProperties oidc, JsonUtil json,
            @Value("${agentflow.audit.retention-enabled:false}") boolean retentionEnabled, @Value("${agentflow.audit.retention-days:365}") int retentionDays) {
        this.sqlMapper = sqlMapper; this.diagnostics = diagnostics; this.assist = assist; this.oidc = oidc; this.json = json;
        this.retentionEnabled = retentionEnabled; this.retentionDays = retentionDays;
    }

    /** 不返回密钥、完整地址、收件地址和人员。 */
    @Transactional(readOnly = true)
    public Report status(Actor actor) {
        actor.requireRole(SystemRole.ADMIN);
        String tenant = actor.tenantId();
        var accounts = sqlMapper.accounts(tenant);
        int saved = sqlMapper.savedProviders(tenant);
        var items = new ArrayList<>(List.of(localLogin(tenant, accounts), secondFactor(accounts), enterpriseLogin(saved), retention(tenant), model(tenant)));
        items.addAll(channels(tenant));
        return new Report(Instant.now(), oidc.enabled() ? oidc.issuer() : null, oidc.enabled() ? oidc.clientId() : null, saved, items);
    }

    private Item localLogin(String tenant, SqlRow accounts) {
        int enabled = accounts.getInt("enabled_count"), total = accounts.getInt("total");
        Instant login = instant(sqlMapper.lastLocalLogin(tenant));
        return item(Capability.LOCAL_LOGIN, IntegrationReadiness.of(total > 0, enabled > 0 && !oidc.enabled(), login, null), login, null,
                total == 0 ? "还没有本地账号。" : "本租户有 " + total + " 个本地账号，" + enabled + " 个在用。"
                        + (oidc.enabled() ? "当前使用企业登录，本地账号不能登录。" : ""), List.of());
    }

    private Item secondFactor(SqlRow accounts) {
        int enabled = accounts.getInt("enabled_count"), bound = accounts.getInt("mfa_count");
        return item(Capability.SECOND_FACTOR, IntegrationReadiness.of(bound > 0, !oidc.enabled(), null, null), null, null,
                bound == 0 ? "还没有账号启用多因素认证，由本人在“账号安全”中绑定。" : enabled + " 个在用账号中，" + bound + " 个已启用多因素认证。", List.of());
    }

    /** 企业登录只看部署配置；租户保存的身份源不会切换当前登录。 */
    private Item enterpriseLogin(int saved) {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        // 能以企业会话读到本页，说明授权、回调和角色映射刚刚真实走通。
        Instant verified = oidc.enabled() && authentication != null && authentication.getPrincipal() instanceof PlatformOidcUser user ? user.getIdToken().getIssuedAt() : null;
        String provider = oidc.enabled() ? "当前登录使用部署配置的企业身份源 " + URI.create(oidc.issuer()).getHost() + "。" : "当前没有启用企业登录。";
        return item(Capability.ENTERPRISE_LOGIN, IntegrationReadiness.of(oidc.enabled() || saved > 0, oidc.enabled(), verified, null), verified, null,
                provider + (saved == 0 ? "" : "本租户另外保存了 " + saved + " 个身份源，保存后不会自动生效。"), List.of());
    }

    private Item retention(String tenant) {
        Instant run = instant(sqlMapper.lastRetentionRun(tenant));
        return item(Capability.AUDIT_RETENTION, IntegrationReadiness.of(retentionEnabled || run != null, retentionEnabled, run, null), run, null,
                (retentionEnabled ? "定时归档已启用，" : "定时归档没有启用，可以手动归档；") + "默认保留 " + retentionDays + " 天。", List.of());
    }

    private Item model(String tenant) {
        SystemDiagnostics.ModelConfiguration configuration;
        try { configuration = diagnostics.modelConfiguration(); }
        catch (DomainException invalid) { return item(Capability.MODEL, State.FAILED, null, null, "模型配置没有通过校验，请部署管理员检查。", List.of()); }
        if (configuration == SystemDiagnostics.ModelConfiguration.DISABLED) return item(Capability.MODEL, State.NOT_CONFIGURED, null, null, "没有启用模型，助手只能查看历史记录。", List.of());
        var targets = new ArrayList<Target>();
        targets.add(target(DEFAULT_PURPOSE));
        assist.getPurposes().keySet().stream().sorted().map(this::target).forEach(targets::add);
        var providers = targets.stream().map(Target::providerId).collect(Collectors.toSet());
        Instant succeeded = null, failed = null;
        for (String state : sqlMapper.recentRuns(tenant, RECENT_RUNS)) {
            var run = json.read(state, JsonNode.class);
            String provider = run.path("providerId").asText(null), outcome = run.path("outcome").asText();
            // 换过提供方后，旧提供方的结果不能说明现在的配置可用。
            if (run.path("completedAt").asText(null) == null || provider != null && !providers.contains(provider)) continue;
            Instant completed = Instant.parse(run.path("completedAt").asText());
            if ("SUCCEEDED".equals(outcome)) succeeded = latest(succeeded, completed);
            else if (CONNECTION_FAILURES.contains(outcome)) failed = latest(failed, completed);
        }
        boolean running = configuration == SystemDiagnostics.ModelConfiguration.CONFIGURED;
        return item(Capability.MODEL, IntegrationReadiness.of(true, running, succeeded, failed), succeeded, failed,
                running ? "模型配置有效，后台已启用。" : "模型配置有效，执行后台没有启用。", targets);
    }

    private Target target(String purpose) {
        return new Target(purpose, assist.providerFor(purpose), assist.modelFor(purpose), assist.uriFor(purpose).getHost());
    }

    private List<Item> channels(String tenant) {
        var configuration = diagnostics.notifications(tenant);
        var deliveries = sqlMapper.deliveries(tenant);
        var result = new ArrayList<Item>();
        for (var channel : NotificationChannel.values()) {
            Instant accepted = delivery(deliveries, channel, Set.of("ACCEPTED")), failed = delivery(deliveries, channel, Set.of("FAILED", "RETRY_WAIT"));
            boolean configured = configuration.channels().contains(channel);
            result.add(item(channel == NotificationChannel.EMAIL ? Capability.EMAIL : Capability.ENTERPRISE_IM,
                    IntegrationReadiness.of(configured, configuration.workerEnabled(), accepted, failed), accepted, failed,
                    !configured ? "本租户没有启用的收件绑定。" : configuration.workerEnabled() ? "已有收件绑定，发送后台已启用。" : "已有收件绑定，发送后台没有启用。", List.of()));
        }
        return result;
    }

    private static Instant delivery(List<SqlRow> rows, NotificationChannel channel, Set<String> statuses) {
        return rows.stream().filter(row -> channel.name().equals(row.getString("channel")) && statuses.contains(row.getString("status")))
                .map(row -> row.getTimestamp("latest_at").toInstant()).reduce(null, AccessStatusService::latest);
    }
    private static Instant latest(Instant current, Instant candidate) { return current == null || candidate.isAfter(current) ? candidate : current; }
    private static Instant instant(Timestamp value) { return value == null ? null : value.toInstant(); }
    private static Item item(Capability capability, State state, Instant succeededAt, Instant failedAt, String message, List<Target> targets) {
        return new Item(capability, state, succeededAt, failedAt, message, List.copyOf(targets));
    }

    /**
     * 工作台展示的接入能力。
     * @author owlzhangfq@gmail.com
     */
    public enum Capability { LOCAL_LOGIN, SECOND_FACTOR, ENTERPRISE_LOGIN, AUDIT_RETENTION, MODEL, EMAIL, ENTERPRISE_IM }

    /**
     * 当前登录实际使用的企业身份源；没有启用时两项为空，用于和已保存的配置对照。
     * @author owlzhangfq@gmail.com
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Report(Instant checkedAt, String activeIssuer, String activeClientId, int savedProviders, List<Item> items) { }

    /**
     * 两个时间分别是最近一次真实成功和失败。
     * @author owlzhangfq@gmail.com
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Item(Capability capability, State state, Instant lastSucceededAt, Instant lastFailedAt, String message, List<Target> targets) { }

    /**
     * 模型用途与目标，只含主机名，不含路径和密钥。
     * @author owlzhangfq@gmail.com
     */
    public record Target(String purpose, String providerId, String model, String host) { }
}
