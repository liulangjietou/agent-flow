package io.agentflow.agent.insights;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.agentflow.agent.AgentExecutionUsage;
import io.agentflow.agent.AgentPricebook;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 租户级运行与效果汇总；空值表示没有样本，不能当作零。不含提示词、业务材料、人员与单据标识。
 * @author owlzhangfq@gmail.com
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record AgentInsightsReport(Instant generatedAt, LocalDate from, LocalDate to, String timeZone, AgentExecutionUsage.Kind kind,
        String providerId, String modelVersion, Statistics total, List<Group> groups, List<Model> models, long unattributedRuns,
        AgentPricebookSource.Status priceStatus, List<CostGroup> costs, Map<AgentPricebook.Unpriced, Long> unpriced, List<Review> reviews) {

    /**
     * 执行与用量统计；未完成的运行单列，不计入成功率、耗时和用量样本。
     * @author owlzhangfq@gmail.com
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Statistics(long runs, long succeeded, long failed, long unfinished, BigDecimal successRatePercent, Map<String, Long> failures,
            Long executionP95Millis, long executionSamples, Long queueP95Millis, long queueSamples,
            long reportedRuns, long notReportedRuns, long invalidUsageRuns, Long inputTokens, Long outputTokens, Long totalTokens,
            Long reasoningTokens, long reasoningKnownRuns) { }

    /**
     * 同一用途、提供方和模型版本的运行；供应商没有返回标识时两项为空。
     * @author owlzhangfq@gmail.com
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Group(AgentExecutionUsage.Kind kind, String providerId, String modelVersion, Statistics statistics) { }

    /**
     * 当前时间和用途内出现过的模型，供页面筛选。
     * @author owlzhangfq@gmail.com
     */
    public record Model(String providerId, String modelVersion) { }

    /**
     * 按模型、价格版本和币种分别合计的估算金额，不同币种不相加。
     * @author owlzhangfq@gmail.com
     */
    public record CostGroup(String providerId, String modelVersion, String priceVersion, String currency, long runs, String amount) { }

    /**
     * 人工复核证据；修改率与字段一致率只在保存了人工修订值的用途上统计。
     * @author owlzhangfq@gmail.com
     */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Review(AgentExecutionUsage.Kind kind, long reviewed, long adopted, long dismissed, long awaitingReview, BigDecimal adoptionRatePercent,
            long comparedRuns, long modifiedRuns, BigDecimal modificationRatePercent, long confirmedFields, long unchangedFields, BigDecimal fieldAgreementPercent) { }
}
