package io.agentflow.agent.insights;

import io.agentflow.agent.AgentExecutionUsage;
import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import org.apache.commons.lang3.StringUtils;
import org.springframework.util.MultiValueMap;

/**
 * 统计条件一次校验；租户只取自当前身份，请求不能指定人员或单据。
 * @author owlzhangfq@gmail.com
 */
public record AgentInsightsQuery(LocalDate from, LocalDate to, AgentExecutionUsage.Kind kind, String providerId, String modelVersion) {
    private static final int DEFAULT_DAYS = 30;
    private static final int MAX_DAYS = 366;
    private static final int MAX_IDENTIFIER_LENGTH = 128;
    private static final Set<String> KEYS = Set.of("from", "to", "kind", "providerId", "modelVersion");

    /** 日期为开始执行的 UTC 自然日，默认近三十天；模型版本必须与提供方一起指定。 */
    static AgentInsightsQuery parse(MultiValueMap<String, String> raw, LocalDate today) {
        if (!KEYS.containsAll(raw.keySet()) || raw.values().stream().anyMatch(values -> values.size() != 1)) throw invalid();
        try {
            var to = raw.containsKey("to") ? LocalDate.parse(raw.getFirst("to")) : today;
            var from = raw.containsKey("from") ? LocalDate.parse(raw.getFirst("from")) : to.minusDays(DEFAULT_DAYS - 1);
            var kind = raw.containsKey("kind") ? AgentExecutionUsage.Kind.valueOf(raw.getFirst("kind")) : null;
            String provider = identifier(raw, "providerId"), model = identifier(raw, "modelVersion");
            if (from.isAfter(to) || to.isAfter(today) || from.getYear() < 1 || ChronoUnit.DAYS.between(from, to) >= MAX_DAYS || model != null && provider == null) throw invalid();
            return new AgentInsightsQuery(from, to, kind, provider, model);
        } catch (IllegalArgumentException | DateTimeException failure) { throw invalid(); }
    }

    OffsetDateTime start() { return from.atStartOfDay().atOffset(ZoneOffset.UTC); }
    OffsetDateTime end() { return to.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC); }
    /** 供应商没有返回标识的运行不能归入所选模型。 */
    boolean matches(AgentExecutionUsage usage) {
        return (providerId == null || providerId.equals(usage.providerId())) && (modelVersion == null || modelVersion.equals(usage.modelVersion()));
    }

    private static String identifier(MultiValueMap<String, String> raw, String key) {
        if (!raw.containsKey(key)) return null;
        String value = raw.getFirst(key);
        if (StringUtils.isBlank(value) || value.length() > MAX_IDENTIFIER_LENGTH || value.chars().anyMatch(Character::isISOControl)) throw invalid();
        return value;
    }
    private static DomainException invalid() { return new DomainException(ErrorCode.INVALID_AGENT_QUERY, "Invalid UTC date range, purpose, provider or model filter"); }
}
