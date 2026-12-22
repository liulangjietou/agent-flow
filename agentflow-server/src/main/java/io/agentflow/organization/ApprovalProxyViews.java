package io.agentflow.organization;

import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import io.agentflow.definition.DefinitionDraftRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * 代理记录的读取投影，管理员页面和本人页面使用同一口径。
 * @author owlzhangfq@gmail.com
 */
@Component
public class ApprovalProxyViews {
    private final OrganizationRepository organization;
    private final DefinitionDraftRepository definitions;

    /** 人员和流程名称按读取时刻展示。 */
    public ApprovalProxyViews(OrganizationRepository organization, DefinitionDraftRepository definitions) {
        this.organization = organization;
        this.definitions = definitions;
    }

    /** 仓储返回 limit+1 条，多出的一条只用于判断是否还有下一页。 */
    public Page page(String tenantId, List<ApprovalProxy> values, int limit) {
        Instant observedAt = Instant.now();
        int count = Math.min(values.size(), limit);
        var items = values.subList(0, count).stream().map(proxy -> view(tenantId, proxy, observedAt)).toList();
        return new Page(items, values.size() > count ? values.get(count - 1).id().toString() : null, observedAt);
    }

    /** 展开一条代理的流程、双方人员和观察时刻状态。 */
    public View view(String tenantId, ApprovalProxy proxy, Instant observedAt) {
        var definition = definitions.findById(tenantId, proxy.definitionId()).orElseThrow(ApprovalProxyViews::notFound);
        return new View(proxy, proxy.statusAt(observedAt), observedAt, definition.key(), definition.version(), definition.name(),
                person(tenantId, proxy.principalId()), person(tenantId, proxy.substituteId()));
    }

    /** 记录或其引用不属于当前租户时统一返回不存在。 */
    public static DomainException notFound() { return new DomainException(ErrorCode.NOT_FOUND, "Approval proxy or its tenant references were not found"); }

    private Person person(String tenantId, UUID id) {
        var person = organization.person(tenantId, id).orElseThrow(ApprovalProxyViews::notFound);
        return new Person(person.id(), person.subject(), person.displayName(), person.canApprove());
    }

    /**
     * 原授权及动态状态分开展示，人员当前资格不改写原记录。
     * @author owlzhangfq@gmail.com
     */
    public record View(ApprovalProxy proxy, ApprovalProxy.Status status, Instant observedAt, String processKey,
                       long definitionVersion, String definitionName, Person principal, Person substitute) { }

    /**
     * 人员身份保持稳定绑定，显示名与本地资格按读取时刻返回。
     * @author owlzhangfq@gmail.com
     */
    public record Person(UUID id, String subject, String displayName, boolean approvalEligible) { }

    /**
     * 分页记录和统一观察时间，不用后台任务维护到期标志。
     * @author owlzhangfq@gmail.com
     */
    public record Page(List<View> items, String nextAfterId, Instant observedAt) { }
}
