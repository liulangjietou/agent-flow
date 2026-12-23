package io.agentflow.definition;

import java.util.List;
import java.util.Optional;

/**
 * 发起范围只追加，不改写已有调整。
 * @author owlzhangfq@gmail.com
 */
public interface DefinitionStartScopeRepository {
    /** 追加一条范围；同一修订已存在时返回并发冲突。 */
    void append(DefinitionStartScope scope);

    /** 读取流程当前范围；从未设置时为空。 */
    Optional<DefinitionStartScope> current(String tenantId, String processKey);

    /** 读取租户内每个设置过范围的流程的当前范围。 */
    List<DefinitionStartScope> current(String tenantId);

    /** 按修订倒序返回最近的调整。 */
    List<DefinitionStartScope> history(String tenantId, String processKey, int limit);
}
