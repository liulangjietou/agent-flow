package io.agentflow.organization;

import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import io.agentflow.common.SystemRole;
import io.agentflow.common.ErrorCode;
import io.agentflow.common.Actor;
import io.agentflow.common.DomainException;
import io.agentflow.definition.DefinitionDraftRepository;
import io.agentflow.definition.DefinitionModels.DraftStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * 管理员或原审批人本人编排代理与人员、发布版本、目录审计；自身期限及撤销转换由代理实体负责。
 * @author owlzhangfq@gmail.com
 */
@Service
public class ApprovalProxyService {
    private static final String CHANGE_KIND = "APPROVAL_PROXY";
    private static final int OPTION_LIMIT = 30;
    private final OrganizationRepository organization;
    private final ApprovalProxyRepository proxies;
    private final DefinitionDraftRepository definitions;
    private final boolean selfServiceEnabled;

    /** 复用目录写锁防止并发建立重叠关系，授权记录与组织审计在同一事务保存。 */
    public ApprovalProxyService(OrganizationRepository organization, ApprovalProxyRepository proxies, DefinitionDraftRepository definitions,
                                @Value("${agentflow.organization.self-service-proxies-enabled:false}") boolean selfServiceEnabled) {
        this.organization = organization; this.proxies = proxies; this.definitions = definitions;
        this.selfServiceEnabled = selfServiceEnabled;
    }

    /** 停用发起不改变流程的在审任务，仍允许为其设置代理。 */
    @Transactional
    public ApprovalProxy create(Actor actor, UUID definitionId, ApprovalProxy.Scope scope, UUID principalId, UUID substituteId,
                                Instant startsAt, Instant endsAt, String reason) {
        actor.requireRole(SystemRole.ADMIN);
        return insert(actor, definitionId, scope, principalId, substituteId, startsAt, endsAt, reason);
    }

    /** 审批人为自己授权，规则与管理员创建完全一致。 */
    @Transactional
    public ApprovalProxy createOwn(Actor actor, UUID definitionId, ApprovalProxy.Scope scope, UUID substituteId,
                                   Instant startsAt, Instant endsAt, String reason) {
        if (!selfServiceEnabled) throw new DomainException(ErrorCode.SELF_SERVICE_PROXY_DISABLED, "Self-service approval proxies are not enabled");
        return insert(actor, definitionId, scope, requireSelf(actor).id(), substituteId, startsAt, endsAt, reason);
    }

    private ApprovalProxy insert(Actor actor, UUID definitionId, ApprovalProxy.Scope scope, UUID principalId, UUID substituteId,
                                 Instant startsAt, Instant endsAt, String reason) {
        var value = new ApprovalProxy(UUID.randomUUID(), definitionId, scope == null ? ApprovalProxy.Scope.VERSION : scope, principalId, substituteId,
                startsAt, endsAt, reason, actor.userId(), Instant.now(), 1, null);
        long directoryRevision = organization.lock(actor.tenantId());
        definitions.findById(actor.tenantId(), value.definitionId()).filter(definition -> definition.status() == DraftStatus.PUBLISHED)
                .orElseThrow(() -> new DomainException(ErrorCode.APPROVAL_PROXY_DEFINITION_REQUIRED, "Approval proxy requires a published definition in this tenant"));
        requirePerson(actor.tenantId(), value.principalId());
        requirePerson(actor.tenantId(), value.substituteId());
        if (proxies.overlaps(actor.tenantId(), value)) {
            throw new DomainException(ErrorCode.APPROVAL_PROXY_OVERLAP, "The principal already has a proxy in this period and definition");
        }
        proxies.insert(actor.tenantId(), value);
        organization.recordChange(actor.tenantId(), directoryRevision, actor.userId(), CHANGE_KIND, value.id(), value, value.createdAt());
        return value;
    }

    /** 管理员可以撤销任意代理。 */
    @Transactional
    public ApprovalProxy revoke(Actor actor, UUID id, long expectedRevision, String reason) {
        actor.requireRole(SystemRole.ADMIN);
        return revokeLocked(actor, id, null, expectedRevision, reason);
    }

    /** 原审批人可以随时收回自己的授权，包括管理员代为设置的；他人的记录按不存在处理。 */
    @Transactional
    public ApprovalProxy revokeOwn(Actor actor, UUID id, long expectedRevision, String reason) {
        return revokeLocked(actor, id, requireSelf(actor).id(), expectedRevision, reason);
    }

    /** 撤销与正在使用原代理的事务共用行锁，保持明确先后顺序与具名原因。 */
    private ApprovalProxy revokeLocked(Actor actor, UUID id, UUID principalId, long expectedRevision, String reason) {
        long directoryRevision = organization.lock(actor.tenantId());
        var original = proxies.lock(actor.tenantId(), id).filter(proxy -> principalId == null || principalId.equals(proxy.principalId()))
                .orElseThrow(() -> new DomainException(ErrorCode.NOT_FOUND, "Approval proxy not found"));
        var value = original.revoke(expectedRevision, actor.userId(), reason, Instant.now());
        proxies.revoke(actor.tenantId(), id, expectedRevision, value.revocation());
        organization.recordChange(actor.tenantId(), directoryRevision, actor.userId(), CHANGE_KIND, value.id(), value, value.revocation().at());
        return value;
    }

    /** 本部署是否允许审批人自助设置代理。 */
    public boolean selfServiceEnabled() { return selfServiceEnabled; }

    /** 当前登录人对应的本地人员；未启用组织或未建档时为空。 */
    public Optional<OrganizationPerson> self(Actor actor) { return organization.personBySubject(actor.tenantId(), actor.userId()); }

    /** 本人作为原审批人或代理人的记录，返回 limit+1 条。 */
    public List<ApprovalProxy> involving(Actor actor, UUID personId, String afterId, int limit) {
        return proxies.list(actor.tenantId(), personId, afterId, limit);
    }

    /** 仅具备审批资格的本人可以读取选项。 */
    public Options options(Actor actor, String person, String process) {
        if (!selfServiceEnabled) throw new DomainException(ErrorCode.SELF_SERVICE_PROXY_DISABLED, "Self-service approval proxies are not enabled");
        var self = requireSelf(actor);
        requirePerson(actor.tenantId(), self.id());
        return new Options(proxies.candidates(actor.tenantId(), person.strip(), self.id(), OPTION_LIMIT),
                proxies.processes(actor.tenantId(), process.strip(), OPTION_LIMIT));
    }

    private OrganizationPerson requireSelf(Actor actor) {
        return self(actor).orElseThrow(() -> new DomainException(ErrorCode.APPROVAL_PROXY_PERSON_REQUIRED, "The current account has no local person record"));
    }

    private void requirePerson(String tenantId, UUID personId) {
        organization.person(tenantId, personId).filter(OrganizationPerson::canApprove)
                .orElseThrow(() -> new DomainException(ErrorCode.APPROVAL_PROXY_PERSON_REQUIRED, "Both proxy participants must be active local approvers in this tenant"));
    }

    /**
     * 每类最多返回固定条数，更多结果通过搜索缩小范围。
     * @author owlzhangfq@gmail.com
     */
    public record Options(List<ApprovalProxyRepository.Candidate> people, List<ApprovalProxyRepository.Process> processes) { }
}
