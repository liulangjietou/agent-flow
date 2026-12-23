package io.agentflow.definition;

import io.agentflow.common.Actor;
import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import io.agentflow.common.SystemRole;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import org.apache.commons.lang3.StringUtils;

/**
 * 流程可发起人员的一次调整。按流程标识生效、覆盖全部版本；空规则表示全员可发起，修订号最大的一条是当前范围。
 * @author owlzhangfq@gmail.com
 */
public record DefinitionStartScope(String tenantId, String processKey, long revision, List<String> rules,
                                   String changedBy, String authorizedRole, Instant changedAt, String reason) {
    public static final int MAX_RULES = 50;
    public static final int MAX_REASON_LENGTH = 2000;

    /** 调整说明是治理事实的一部分；规则去重并保持选择顺序。 */
    public DefinitionStartScope {
        if (StringUtils.isBlank(reason) || reason.length() > MAX_REASON_LENGTH) {
            throw new DomainException(ErrorCode.INVALID_START_SCOPE, "Start scope reason must contain 1 to 2000 characters");
        }
        if (rules == null || rules.size() > MAX_RULES || rules.stream().anyMatch(StringUtils::isBlank)) {
            throw new DomainException(ErrorCode.INVALID_START_SCOPE, "Start scope must contain at most 50 rules");
        }
        rules = List.copyOf(new LinkedHashSet<>(rules));
        reason = reason.strip();
    }

    /** 由流程管理员在已读到的修订上生成下一条范围。 */
    public static DefinitionStartScope next(Actor actor, String processKey, long currentRevision, long expectedRevision,
                                            List<String> rules, String reason, Instant changedAt) {
        SystemRole role;
        if (actor.hasRole(SystemRole.ADMIN)) role = SystemRole.ADMIN;
        else if (actor.hasRole(SystemRole.PROCESS_ADMIN)) role = SystemRole.PROCESS_ADMIN;
        else throw new DomainException(ErrorCode.FORBIDDEN, "Process administrator role is required");
        if (currentRevision != expectedRevision) throw new DomainException(ErrorCode.CONCURRENCY_CONFLICT, "Start scope has changed");
        return new DefinitionStartScope(actor.tenantId(), processKey, currentRevision + 1, rules, actor.userId(), role.name(), changedAt, reason);
    }

    /** 没有规则时不限制发起人。 */
    public boolean unrestricted() { return rules.isEmpty(); }
}
