package io.agentflow.approval;

import io.agentflow.common.SystemRole;
import io.agentflow.common.ErrorCode;
import io.agentflow.approval.model.Application;
import io.agentflow.approval.model.ApplicationStatus;
import io.agentflow.approval.model.SubmissionRound;
import io.agentflow.approval.repository.SubmissionRoundRepository;
import io.agentflow.approval.service.ApplicationParticipantPort;
import io.agentflow.approval.service.TaskRecipientDirectory;
import io.agentflow.common.CurrentActor;
import io.agentflow.common.Actor;
import io.agentflow.common.DomainException;
import io.agentflow.form.FormFieldProjection;
import io.agentflow.form.FormSchema;
import org.springframework.stereotype.Service;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 已完成申请授权后的字段投影边界；只构造展示副本，不修改业务原文或引擎条件变量。
 * @author owlzhangfq@gmail.com
 */
@Service
public class ApplicationFieldViews {
    private final CurrentActor actors;
    private final List<ApplicationParticipantPort> participants;
    private final TaskRecipientDirectory recipients;
    private final SubmissionRoundRepository rounds;

    /** 节点身份取引擎事实，字段规则取提交时已经固定的表单版本。 */
    public ApplicationFieldViews(CurrentActor actors, List<ApplicationParticipantPort> participants,
                                 TaskRecipientDirectory recipients, SubmissionRoundRepository rounds) {
        this.actors = actors; this.participants = List.copyOf(participants); this.recipients = recipients; this.rounds = rounds;
    }

    /** 当前申请只在审批中使用当前节点权限，补正内容不沿用上一轮的节点权限。 */
    public ApplicationResponse application(Application application) {
        var view = attachmentView(application, null);
        return new ApplicationResponse(application.id(), application.tenantId(), application.businessNo(), application.processKey(),
                application.definitionVersion(), application.createdBy(), application.title(), view.payload(), application.status(),
                application.roundNo(), application.version(), view.schema(), application.businessReference());
    }

    /** 文件元数据和下载必须使用与页面相同的当轮字段投影，不能沿用前端显示结果授权。 */
    public FormFieldProjection attachmentView(Application application, Integer roundNo) {
        return attachmentViewForActor(actors.actor(), application, roundNo);
    }

    /** 后台以重新认证的主体复用当轮字段规则，跨租户不能借申请人同名绕过投影。 */
    public FormFieldProjection attachmentViewForActor(Actor actor, Application application, Integer roundNo) {
        if (!actor.tenantId().equals(application.tenantId())) throw new DomainException(ErrorCode.NOT_FOUND, "Application not found");
        if (roundNo != null) {
            if (roundNo < 1) throw new DomainException(ErrorCode.INVALID_ATTACHMENT_QUERY, "Round number must be positive");
            var round = rounds.findByRound(application.tenantId(), application.id(), roundNo)
                    .orElseThrow(() -> new DomainException(ErrorCode.NOT_FOUND, "Submission round not found"));
            return project(actor, application, round.formSchema(), round.payload(), round.processInstanceId());
        }
        String process = application.status() == ApplicationStatus.IN_APPROVAL
                ? rounds.findByRound(application.tenantId(), application.id(), application.roundNo()).map(SubmissionRound::processInstanceId).orElse(null) : null;
        return project(actor, application, application.formSchema(), application.payload(), process);
    }

    /** 每轮只使用该轮的节点参与事实；不能从其他轮次继承更宽的权限。 */
    public SubmissionRoundResponse round(Application application, SubmissionRound round) {
        var view = project(application, round.formSchema(), round.payload(), round.processInstanceId());
        return new SubmissionRoundResponse(round.roundNo(), round.processInstanceId(), round.definitionVersion(), round.title(),
                view.payload(), round.submittedBy(), round.submittedAt(), round.status(), round.reason(), round.completedBy(),
                round.completedAt(), view.schema(), round.initiatorContext(), round.risk());
    }

    /** 审批中的修改沿用当轮字段权限；同一轮的多次修改共用一次权限读取。 */
    public RoundFields roundFields(Application application, int roundNo) {
        var round = rounds.findByRound(application.tenantId(), application.id(), roundNo)
                .orElseThrow(() -> new DomainException(ErrorCode.NOT_FOUND, "Submission round not found"));
        Actor actor = actors.actor();
        return new RoundFields(round.formSchema(), unrestricted(actor, application) ? null : readableNodes(actor, application, round.processInstanceId()));
    }

    /** 自由文本模型结果无法可靠逐字段脱敏；看不到完整输入的身份不能读取这次完整运行记录。 */
    public void requireFullAssistInput(Application application, int roundNo) {
        var round = rounds.findByRound(application.tenantId(), application.id(), roundNo).orElse(null);
        var view = round == null ? project(application, application.formSchema(), application.payload(), null)
                : project(application, round.formSchema(), round.payload(), round.processInstanceId());
        if (view.restricted()) throw new DomainException(ErrorCode.FORBIDDEN, "Field permissions do not allow reading the complete assist result");
    }

    private FormFieldProjection project(Application application, FormSchema schema, Map<String, Object> payload, String process) {
        return project(actors.actor(), application, schema, payload, process);
    }

    private FormFieldProjection project(Actor actor, Application application, FormSchema schema, Map<String, Object> payload, String process) {
        if (unrestricted(actor, application) || schema == null) return new FormFieldProjection(schema, payload, false);
        return FormFieldProjection.forNodes(schema, payload, readableNodes(actor, application, process));
    }

    private static boolean unrestricted(Actor actor, Application application) { return actor.userId().equals(application.createdBy()); }

    private Set<String> readableNodes(Actor actor, Application application, String process) {
        return process != null && actor.hasRole(SystemRole.APPROVER) && recipients.eligible(actor.tenantId(), actor.userId())
                ? participants.stream().flatMap(port -> port.readableNodes(application.tenantId(), process, actor).stream())
                    .collect(java.util.stream.Collectors.toUnmodifiableSet()) : Set.of();
    }

    /**
     * 查看人在一个提交轮次的字段权限；nodes 为空引用表示发起人，不受限制。
     * @author owlzhangfq@gmail.com
     */
    public record RoundFields(FormSchema schema, Set<String> nodes) {
        /** 只展示发生变化的字段，不携带引用其他字段的规则。 */
        public FormFieldProjection changed(Set<String> keys, Map<String, Object> values) {
            var changed = new FormSchema(schema.schemaVersion(), schema.fields().stream()
                    .filter(field -> keys.contains(field.key())).map(FormSchema.Field::withoutRules).toList());
            return nodes == null ? new FormFieldProjection(changed, values, false) : FormFieldProjection.forNodes(changed, values, nodes);
        }
    }
}
