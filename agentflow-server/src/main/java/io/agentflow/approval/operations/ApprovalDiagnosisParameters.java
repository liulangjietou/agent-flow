package io.agentflow.approval.operations;

import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 诊断列表的入口白名单；游标只记录扫描位置，不携带身份或权限。
 * @author owlzhangfq@gmail.com
 */
public record ApprovalDiagnosisParameters(ApprovalDiagnosis.Kind kind, String processKey, Long definitionVersion, UUID applicationId,
                                          Instant from, Instant to, int limit, Instant afterTime, UUID afterId) {
    private static final Set<String> KEYS = Set.of("kind", "processKey", "definitionVersion", "applicationId", "from", "to", "limit", "cursor");
    private static final int DEFAULT_LIMIT = 30;
    private static final int MAX_LIMIT = 100;
    private static final int MAX_KEY_LENGTH = 128;
    private static final int MAX_CURSOR_LENGTH = 256;
    private static final String CURSOR_SEPARATOR = "\n";

    /** 日期为本轮提交的 UTC 自然日，不填则不限；租户只取自当前身份。 */
    public static ApprovalDiagnosisParameters parse(Map<String, String> raw) {
        if (!KEYS.containsAll(raw.keySet())) throw invalid();
        try {
            String key = raw.getOrDefault("processKey", "").strip();
            Long version = raw.containsKey("definitionVersion") ? Long.valueOf(raw.get("definitionVersion")) : null;
            var kind = raw.containsKey("kind") ? ApprovalDiagnosis.Kind.valueOf(raw.get("kind")) : null;
            var application = raw.containsKey("applicationId") ? uuid(raw.get("applicationId")) : null;
            LocalDate from = raw.containsKey("from") ? LocalDate.parse(raw.get("from")) : null, to = raw.containsKey("to") ? LocalDate.parse(raw.get("to")) : null;
            int limit = raw.containsKey("limit") ? Integer.parseInt(raw.get("limit")) : DEFAULT_LIMIT;
            if (limit < 1 || limit > MAX_LIMIT || key.length() > MAX_KEY_LENGTH || key.chars().anyMatch(Character::isISOControl)
                    || version != null && (version < 1 || version > Integer.MAX_VALUE || key.isEmpty())
                    || from != null && (from.getYear() < 1 || to != null && from.isAfter(to)) || to != null && (to.getYear() < 1 || to.getYear() > 9998)) throw invalid();
            Instant afterTime = null; UUID afterId = null;
            if (raw.containsKey("cursor")) {
                if (raw.get("cursor").length() > MAX_CURSOR_LENGTH) throw invalid();
                String[] parts = new String(Base64.getUrlDecoder().decode(raw.get("cursor")), StandardCharsets.UTF_8).split(CURSOR_SEPARATOR, -1);
                if (parts.length != 2) throw invalid();
                afterTime = Instant.parse(parts[0]); afterId = uuid(parts[1]);
            }
            return new ApprovalDiagnosisParameters(kind, key, version, application, from == null ? null : from.atStartOfDay().toInstant(ZoneOffset.UTC),
                    to == null ? null : to.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC), limit, afterTime, afterId);
        } catch (IllegalArgumentException | DateTimeException failure) { throw invalid(); }
    }

    /** 创建时间不随申请修改改变，与编号一起稳定定位。 */
    static String cursor(Instant createdAt, UUID id) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString((createdAt + CURSOR_SEPARATOR + id).getBytes(StandardCharsets.UTF_8));
    }

    /** 不指定类型时只列需要关注的项目，正常等待须明确选择。 */
    boolean includes(ApprovalDiagnosis.Reason reason) { return kind == null ? reason.kind() != ApprovalDiagnosis.Kind.WAITING : reason.kind() == kind; }

    private static UUID uuid(String value) {
        var id = UUID.fromString(value);
        if (!id.toString().equalsIgnoreCase(value)) throw invalid();
        return id;
    }
    private static DomainException invalid() {
        return new DomainException(ErrorCode.INVALID_OPERATIONS_QUERY, "Invalid diagnosis type, UTC date range, process, limit or cursor");
    }
}
