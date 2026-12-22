package io.agentflow.attachment;

import io.agentflow.common.ErrorCode;
import io.agentflow.approval.model.Application;
import io.agentflow.common.DomainException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.stereotype.Service;

/**
 * 跨申请与附件的引用核对，在申请写事务中执行，领域聚合不依赖文件系统。
 * @author owlzhangfq@gmail.com
 */
@Service
public class AttachmentReferenceService {
    private final JdbcAttachmentRepository files;
    private final LocalAttachmentStore store;
    /** 注入本用例共享的持久化依赖。 */
    public AttachmentReferenceService(JdbcAttachmentRepository files, LocalAttachmentStore store) { this.files = files; this.store = store; }

    /** 草稿可保存尚在上传的引用；提交前每份文件必须准备完成且内容完整。 */
    public void validate(Application application, boolean submitted) {
        for (var reference : AttachmentReferences.collect(application.formSchema(), application.payload())) {
            Attachment file;
            try { file = files.get(application.tenantId(), application.id(), reference.id()); }
            catch (DomainException missing) { throw new DomainException(ErrorCode.INVALID_ATTACHMENT_REFERENCE, "Attachment does not belong to this application"); }
            if (!file.fieldPath().equals(reference.fieldPath())) throw new DomainException(ErrorCode.INVALID_ATTACHMENT_REFERENCE, "Attachment belongs to a different field");
            if (submitted) { file.requireReady(); store.read(file); }
        }
    }

    /** 删除草稿的附件登记；事务提交后才清理文件，回滚时原件仍可使用。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void deleteDraftFiles(Application application) {
        var owned = files.findAll(application.tenantId(), application.id());
        if (owned.isEmpty()) return;
        files.deleteAll(application.tenantId(), application.id());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { owned.forEach(store::remove); }
        });
    }

    /** 服务已核对本次引用；轮次行和附件引用一并提交或回滚。 */
    public void freeze(Application application) {
        for (var reference : AttachmentReferences.collect(application.formSchema(), application.payload())) {
            files.freeze(files.get(application.tenantId(), application.id(), reference.id()), application.roundNo());
        }
    }
}
