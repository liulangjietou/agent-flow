package io.agentflow.approval.operations;

import io.agentflow.common.CurrentActor;
import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import io.agentflow.common.SystemRole;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 审批耗时与积压分析，仅 ADMIN 可读，与审批运营报告使用相同的筛选规则。
 * @author owlzhangfq@gmail.com
 */
@RestController
@RequestMapping("/api/v1/operations/approval-efficiency")
public class ApprovalEfficiencyController {
    private static final int MAX_KEY_LENGTH = 128;
    private static final int MAX_NODE_LENGTH = 255;
    private static final Set<String> WAITING_PARAMETERS = Set.of("processKey", "definitionVersion", "nodeId", "organization", "afterStartedAt", "afterId");
    private final CurrentActor currentActor;
    private final ApprovalEfficiencyReadPort reader;

    /** 入口承担授权与参数校验。 */
    public ApprovalEfficiencyController(CurrentActor currentActor, ApprovalEfficiencyReadPort reader) { this.currentActor = currentActor; this.reader = reader; }

    /** 历史耗时与当前积压。 */
    @GetMapping
    public ResponseEntity<ApprovalEfficiencyReadPort.Report> report(@RequestParam Map<String, String> raw) {
        var actor = currentActor.actor();
        actor.requireRole(SystemRole.ADMIN);
        Instant now = Instant.now();
        var query = OperationsQueryParameters.parse(raw, now.atOffset(ZoneOffset.UTC).toLocalDate());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(reader.read(actor.tenantId(), query, now));
    }

    /** 一个节点当前等待的申请。 */
    @GetMapping("/waiting")
    public ResponseEntity<ApprovalEfficiencyReadPort.WaitingPage> waiting(@RequestParam Map<String, String> raw) {
        var actor = currentActor.actor();
        actor.requireRole(SystemRole.ADMIN);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(reader.waiting(actor.tenantId(), waitingQuery(raw), Instant.now()));
    }

    private static ApprovalEfficiencyReadPort.WaitingQuery waitingQuery(Map<String, String> raw) {
        String key = raw.getOrDefault("processKey", "").strip(), node = raw.getOrDefault("nodeId", ""), organization = raw.getOrDefault("organization", "").strip();
        String afterId = raw.get("afterId"), afterStartedAt = raw.get("afterStartedAt");
        if (!WAITING_PARAMETERS.containsAll(raw.keySet()) || invalid(key, MAX_KEY_LENGTH) || invalid(node, MAX_NODE_LENGTH)
                || !organization.isEmpty() && invalid(organization, MAX_KEY_LENGTH) || (afterId == null) != (afterStartedAt == null)) throw invalid();
        try {
            int version = Integer.parseInt(raw.getOrDefault("definitionVersion", ""));
            if (version < 1) throw invalid();
            return new ApprovalEfficiencyReadPort.WaitingQuery(key, version, node, organization,
                    afterStartedAt == null ? null : Instant.parse(afterStartedAt), afterId == null ? null : UUID.fromString(afterId).toString());
        } catch (DateTimeException | IllegalArgumentException failure) { throw invalid(); }
    }

    private static boolean invalid(String value, int maxLength) {
        return StringUtils.isBlank(value) || value.length() > maxLength || value.chars().anyMatch(Character::isISOControl);
    }

    private static DomainException invalid() { return new DomainException(ErrorCode.INVALID_OPERATIONS_QUERY, "Invalid node, version, organization or page position"); }
}
