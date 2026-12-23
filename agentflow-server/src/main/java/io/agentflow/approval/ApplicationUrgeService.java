package io.agentflow.approval;

import io.agentflow.approval.mapper.ApplicationUrgeMapper;
import io.agentflow.approval.model.ApplicationStatus;
import io.agentflow.approval.service.ApplicationAuditPort;
import io.agentflow.common.CurrentActor;
import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import io.agentflow.notification.ApprovalNotificationService;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 申请人催办：提醒当前实际处理人，不改变申请版本、任务或处理期限。
 * @author owlzhangfq@gmail.com
 */
@Service
public class ApplicationUrgeService {
    private final ApprovalApplicationFacade applications;
    private final SubprocessExecutionLocks locks;
    private final ApprovalNotificationService notifications;
    private final ApplicationAuditPort audit;
    private final ApplicationUrgeMapper sqlMapper;
    private final CurrentActor actors;
    private final Duration interval;

    /** 间隔按部署配置，避免处理人收到连续提醒。 */
    public ApplicationUrgeService(ApprovalApplicationFacade applications, SubprocessExecutionLocks locks, ApprovalNotificationService notifications,
                                  ApplicationAuditPort audit, ApplicationUrgeMapper sqlMapper, CurrentActor actors,
                                  @Value("${agentflow.urge.interval:PT1H}") Duration interval) {
        if (interval.isNegative()) throw new IllegalArgumentException("agentflow.urge.interval must not be negative");
        this.applications = applications;
        this.locks = locks;
        this.notifications = notifications;
        this.audit = audit;
        this.sqlMapper = sqlMapper;
        this.actors = actors;
        this.interval = interval;
    }

    /** 申请行锁保证同时点击只发送一次；提醒、审计和外发意向一并提交。 */
    @Transactional
    public Receipt urge(UUID id, String comment) {
        var actor = actors.actor();
        var visible = applications.get(id);
        if (!visible.createdBy().equals(actor.userId())) throw new DomainException(ErrorCode.FORBIDDEN, "Only the applicant can send a reminder");
        var application = locks.lock(visible);
        if (application.status() != ApplicationStatus.IN_APPROVAL) {
            throw new DomainException(ErrorCode.DOMAIN_RULE_VIOLATION, "Only an application in approval can be reminded");
        }
        Instant now = Instant.now();
        Timestamp last = sqlMapper.lastUrgedAt(application.tenantId(), id.toString());
        if (last != null && last.toInstant().plus(interval).isAfter(now)) {
            throw new DomainException(ErrorCode.URGE_TOO_FREQUENT, "Handlers were reminded recently; the next reminder is allowed at " + last.toInstant().plus(interval));
        }
        int recipients = notifications.urged(application, actor.userId(), comment, now);
        if (recipients == 0) {
            boolean paused = !notifications.unfinishedAudience(application).isEmpty() && notifications.pendingTaskIds(application).isEmpty();
            if (paused) throw new DomainException(ErrorCode.INSTANCE_PAUSED, "The approval round is paused");
            throw new DomainException(ErrorCode.URGE_NO_RECIPIENTS, "There is no other handler to remind");
        }
        audit.record(new ApplicationAuditPort.ApplicationOperation(application.tenantId(), application.businessNo(), id, application.version(),
                application.roundNo(), null, actor.userId(), ApplicationAuditPort.Action.URGE, application.status(), application.status(), comment));
        return new Receipt(id, application.roundNo(), recipients, now.plus(interval));
    }

    /**
     * 只返回提醒人数，不向申请人公开处理人名单。
     * @author owlzhangfq@gmail.com
     */
    public record Receipt(UUID applicationId, int roundNo, int recipients, Instant nextAllowedAt) { }
}
