package io.agentflow.approval;

import io.agentflow.approval.mapper.ApplicationDraftMapper;
import io.agentflow.approval.service.ApplicationAuditPort;
import io.agentflow.attachment.AttachmentReferenceService;
import io.agentflow.common.CurrentActor;
import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 删除从未提交的草稿。提交过的申请具有审批事实，只能作废，不能删除。
 * @author owlzhangfq@gmail.com
 */
@Service
public class ApplicationDraftService {
    private final ApprovalApplicationFacade applications;
    private final SubprocessExecutionLocks locks;
    private final AttachmentReferenceService attachments;
    private final ApplicationAuditPort audit;
    private final ApplicationDraftMapper sqlMapper;
    private final CurrentActor actors;

    /** 删除涉及的内容、附件登记和审计使用同一事务。 */
    public ApplicationDraftService(ApprovalApplicationFacade applications, SubprocessExecutionLocks locks, AttachmentReferenceService attachments,
                                   ApplicationAuditPort audit, ApplicationDraftMapper sqlMapper, CurrentActor actors) {
        this.applications = applications;
        this.locks = locks;
        this.attachments = attachments;
        this.audit = audit;
        this.sqlMapper = sqlMapper;
        this.actors = actors;
    }

    /** 仅申请人可删除；单号随即可以重新使用，审计保留删除人和单号，不保留表单内容。 */
    @Transactional
    public Receipt delete(UUID id, long expectedVersion) {
        var actor = actors.actor();
        var visible = applications.get(id);
        if (!visible.createdBy().equals(actor.userId())) throw new DomainException(ErrorCode.FORBIDDEN, "Only the applicant can delete this draft");
        locks.requireRoot(visible);
        var application = locks.lock(visible);
        application.requireDeletable(expectedVersion);
        // 结构化单据关联预算、票据等占用，由业务作废流程负责释放。
        if (application.businessReference() != null) {
            throw new DomainException(ErrorCode.USE_BUSINESS_ENDPOINT, "A structured business draft must be cancelled through its business endpoint");
        }
        String tenant = application.tenantId(), key = id.toString();
        // 助手正在后台读取这份草稿，等待其结束可避免结果写回时失去归属。
        if (sqlMapper.countActiveAssistRuns(tenant, key) > 0) throw new DomainException(ErrorCode.AGENT_RUN_ACTIVE, "A draft assistant run is still active");
        attachments.deleteDraftFiles(application);
        sqlMapper.deleteAssistTransitions(tenant, key);
        sqlMapper.deleteAssistRuns(tenant, key);
        if (sqlMapper.deleteDraft(tenant, key, expectedVersion) != 1) {
            throw new DomainException(ErrorCode.CONCURRENCY_CONFLICT, "Application version has changed");
        }
        audit.record(new ApplicationAuditPort.ApplicationOperation(tenant, application.businessNo(), id, application.version(), application.roundNo(),
                null, actor.userId(), ApplicationAuditPort.Action.DELETE, application.status(), null, null));
        return new Receipt(id, application.businessNo());
    }

    /**
     * 删除结果只确认对象，不回显已经删除的内容。
     * @author owlzhangfq@gmail.com
     */
    public record Receipt(UUID applicationId, String businessNo) { }
}
