package io.agentflow.definition;

import io.agentflow.common.Actor;
import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import io.agentflow.organization.LocalOrganizationDirectory;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 流程发起范围的设置和判断；目录过滤与新建、首次提交使用同一判断。
 * @author owlzhangfq@gmail.com
 */
@Service
public class DefinitionStartScopeService {
    private static final int HISTORY_LIMIT = 20;
    private final DefinitionStartScopeRepository scopes;
    private final DefinitionDraftRepository definitions;
    private final LocalOrganizationDirectory directory;

    /** 人员和组织规则统一由本地目录展开。 */
    public DefinitionStartScopeService(DefinitionStartScopeRepository scopes, DefinitionDraftRepository definitions, LocalOrganizationDirectory directory) {
        this.scopes = scopes;
        this.definitions = definitions;
        this.directory = directory;
    }

    /** 新增规则必须来自当前目录；已保存但后来失效的规则可以保留，便于逐条清理。 */
    @Transactional
    public View change(Actor actor, UUID definitionId, long expectedRevision, List<String> rules, String reason) {
        String key = processKey(actor.tenantId(), definitionId);
        var current = scopes.current(actor.tenantId(), key);
        var next = DefinitionStartScope.next(actor, key, current.map(DefinitionStartScope::revision).orElse(0L), expectedRevision,
                rules, reason, Instant.now());
        var known = selectable(actor.tenantId()).stream().map(DefinitionAssigneeDirectory.Option::rule).collect(Collectors.toSet());
        current.ifPresent(value -> known.addAll(value.rules()));
        if (!known.containsAll(next.rules())) throw new DomainException(ErrorCode.INVALID_START_SCOPE, "Start scope contains an unavailable person, role or unit");
        scopes.append(next);
        return view(actor.tenantId(), definitionId);
    }

    /** 返回当前范围、最近调整和可选对象。 */
    @Transactional(readOnly = true)
    public View view(String tenantId, UUID definitionId) {
        String key = processKey(tenantId, definitionId);
        var history = scopes.history(tenantId, key, HISTORY_LIMIT);
        var current = history.isEmpty() ? List.<String>of() : history.get(0).rules();
        return new View(key, history.isEmpty() ? 0 : history.get(0).revision(), current, selectable(tenantId), history);
    }

    /** 新建和首次提交前核对；管理员也受同一范围约束。 */
    public void requireAllowed(Actor actor, String processKey) {
        if (scopes.current(actor.tenantId(), processKey).filter(scope -> !allows(scope, actor)).isPresent()) {
            throw new DomainException(ErrorCode.START_SCOPE_DENIED, "The current account is outside the start scope of this process");
        }
    }

    /** 当前账号不能发起的流程标识，供目录在数据库分页前排除。 */
    public List<String> excludedKeys(Actor actor) {
        return scopes.current(actor.tenantId()).stream().filter(scope -> !allows(scope, actor)).map(DefinitionStartScope::processKey).toList();
    }

    private boolean allows(DefinitionStartScope scope, Actor actor) {
        return scope.unrestricted() || scope.rules().stream().anyMatch(rule -> matches(rule, actor));
    }

    /** 本地组织规则按目录当前成员判断，其余角色以本次登录的角色为准。 */
    private boolean matches(String rule, Actor actor) {
        if (LocalOrganizationDirectory.isLocalRule(rule)) return directory.copyMembers(actor.tenantId(), rule).contains(actor.userId());
        if (rule.startsWith("user:")) return rule.substring("user:".length()).equals(actor.userId());
        return actor.roles().contains(rule.substring("role:".length()));
    }

    /** 主管等动态规则依赖一次具体发起，不能用于判断谁可以发起。 */
    private List<DefinitionAssigneeDirectory.Option> selectable(String tenantId) {
        return directory.copyOptions(tenantId).stream().filter(option -> !option.contextual()).toList();
    }

    private String processKey(String tenantId, UUID definitionId) {
        return definitions.findById(tenantId, definitionId).map(DefinitionModels.DefinitionDraft::key)
                .orElseThrow(() -> new DomainException(ErrorCode.NOT_FOUND, "Process definition not found"));
    }

    /**
     * 修订为 0 表示从未设置范围。
     * @author owlzhangfq@gmail.com
     */
    public record View(String processKey, long revision, List<String> rules, List<DefinitionAssigneeDirectory.Option> options,
                       List<DefinitionStartScope> history) { }
}
