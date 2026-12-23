package io.agentflow.agent.insights;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.agent.AgentExecutionUsage;
import io.agentflow.agent.AgentPricebook;
import io.agentflow.agent.insights.mapper.AgentInsightsMapper;
import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import io.agentflow.common.JsonUtil;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 按页读完范围内的全部运行后汇总，不受本人列表的一百条限制；范围过大时拒绝，不返回部分结果。
 * @author owlzhangfq@gmail.com
 */
@Service
public class AgentInsightsService {
    static final int MAX_RUNS = 100_000;
    private static final int PAGE_SIZE = 500;
    private static final String TIME_ZONE = "UTC";
    private static final Comparator<String> NULLS_LAST = Comparator.nullsLast(Comparator.naturalOrder());
    private final AgentInsightsMapper mapper;
    private final AgentPricebookSource prices;
    private final JsonUtil json;

    /** 价格与运行分别读取，价格不可用时仍返回运行统计。 */
    public AgentInsightsService(AgentInsightsMapper mapper, AgentPricebookSource prices, JsonUtil json) { this.mapper = mapper; this.prices = prices; this.json = json; }

    /** 同一快照内计数与分页，避免执行中的运行在两页之间重复或遗漏。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AgentInsightsReport read(String tenant, AgentInsightsQuery query, Instant now) {
        String kind = query.kind() == null ? null : query.kind().name();
        if (mapper.count(tenant, query.start(), query.end(), kind) > MAX_RUNS) {
            throw new DomainException(ErrorCode.AGENT_INSIGHTS_RANGE_TOO_LARGE, "Too many agent runs in this range, choose a shorter period or one purpose");
        }
        var book = prices.load();
        var summary = new Summary(query, book.prices());
        OffsetDateTime afterTime = null; String afterRun = null, afterKind = null;
        while (true) {
            var page = mapper.page(tenant, query.start(), query.end(), kind, afterTime, afterRun, afterKind, PAGE_SIZE);
            for (var row : page) {
                String review = row.getString("review_json");
                summary.add(json.read(row.getString("state_json"), AgentExecutionUsage.class), row.getString("review_status"), review == null ? null : json.read(review, JsonNode.class));
            }
            if (page.size() < PAGE_SIZE) break;
            var last = page.get(page.size() - 1);
            afterTime = last.getTimestamp("recorded_at").toInstant().atOffset(ZoneOffset.UTC); afterRun = last.getString("run_id"); afterKind = last.getString("kind");
        }
        return summary.report(now, book.status());
    }

    /**
     * 单次查询内的累计状态，不跨请求共享。
     * @author owlzhangfq@gmail.com
     */
    private static final class Summary {
        private final AgentInsightsQuery query;
        private final AgentPricebook prices;
        private final AgentRunTally total = new AgentRunTally();
        private final Map<GroupKey, AgentRunTally> groups = new HashMap<>();
        private final TreeSet<AgentInsightsReport.Model> models = new TreeSet<>(Comparator.comparing(AgentInsightsReport.Model::providerId).thenComparing(AgentInsightsReport.Model::modelVersion));
        private final Map<CostKey, Amount> costs = new HashMap<>();
        private final Map<AgentPricebook.Unpriced, Long> unpriced = new EnumMap<>(AgentPricebook.Unpriced.class);
        private final Map<AgentExecutionUsage.Kind, AgentReviewTally> reviews = new EnumMap<>(AgentExecutionUsage.Kind.class);
        private long unattributed;

        private Summary(AgentInsightsQuery query, AgentPricebook prices) { this.query = query; this.prices = prices; }

        private void add(AgentExecutionUsage usage, String reviewStatus, JsonNode review) {
            boolean identified = usage.providerId() != null && usage.modelVersion() != null;
            if (identified) models.add(new AgentInsightsReport.Model(usage.providerId(), usage.modelVersion()));
            else unattributed++;
            if (!query.matches(usage)) return;
            total.add(usage);
            groups.computeIfAbsent(new GroupKey(usage.kind(), usage.providerId(), usage.modelVersion()), key -> new AgentRunTally()).add(usage);
            if (!AgentRunTally.UNFINISHED.equals(usage.outcome())) price(usage);
            if (reviewStatus != null) reviews.computeIfAbsent(usage.kind(), key -> new AgentReviewTally()).add(usage.kind(), reviewStatus, review);
        }

        /** 失败的执行如果已返回用量，同样产生费用。 */
        private void price(AgentExecutionUsage usage) {
            if (AgentRunTally.INVALID.equals(usage.usageStatus())) { unpriced.merge(AgentPricebook.Unpriced.USAGE_INVALID, 1L, Long::sum); return; }
            var result = prices.estimate(new AgentPricebook.Consumption(usage.providerId(), usage.modelVersion(), usage.startedAt(), usage.inputTokens(), usage.outputTokens(),
                    usage.totalTokens(), usage.reasoningTokens(), usage.reasoningOutsideOutput()));
            if (result.cost() == null) { unpriced.merge(result.reason(), 1L, Long::sum); return; }
            costs.merge(new CostKey(usage.providerId(), usage.modelVersion(), result.cost().priceVersion(), result.cost().currency()), new Amount(1, result.cost().amount()), Amount::plus);
        }

        private AgentInsightsReport report(Instant now, AgentPricebookSource.Status status) {
            var ordered = groups.entrySet().stream().sorted(Map.Entry.comparingByKey(Comparator.comparing(GroupKey::kind).thenComparing(GroupKey::providerId, NULLS_LAST)
                    .thenComparing(GroupKey::modelVersion, NULLS_LAST))).map(entry -> new AgentInsightsReport.Group(entry.getKey().kind(), entry.getKey().providerId(),
                    entry.getKey().modelVersion(), entry.getValue().result())).toList();
            var amounts = costs.entrySet().stream().sorted(Map.Entry.comparingByKey(Comparator.comparing(CostKey::providerId).thenComparing(CostKey::modelVersion)
                    .thenComparing(CostKey::priceVersion).thenComparing(CostKey::currency))).map(entry -> new AgentInsightsReport.CostGroup(entry.getKey().providerId(), entry.getKey().modelVersion(),
                    entry.getKey().priceVersion(), entry.getKey().currency(), entry.getValue().runs(), entry.getValue().value().toPlainString())).toList();
            var reviewed = new ArrayList<AgentInsightsReport.Review>();
            reviews.forEach((kind, tally) -> { if (!tally.empty()) reviewed.add(tally.result(kind)); });
            return new AgentInsightsReport(now, query.from(), query.to(), TIME_ZONE, query.kind(), query.providerId(), query.modelVersion(), total.result(), ordered,
                    List.copyOf(models), unattributed, status, amounts, unpriced, List.copyOf(reviewed));
        }
    }

    /**
     * 供应商没有返回标识时后两项为空，单独成组。
     * @author owlzhangfq@gmail.com
     */
    private record GroupKey(AgentExecutionUsage.Kind kind, String providerId, String modelVersion) { }

    /**
     * 价格版本与币种任一不同都分开合计。
     * @author owlzhangfq@gmail.com
     */
    private record CostKey(String providerId, String modelVersion, String priceVersion, String currency) { }

    /**
     * 金额按十进制精确累加。
     * @author owlzhangfq@gmail.com
     */
    private record Amount(long runs, BigDecimal value) {
        private Amount plus(Amount other) { return new Amount(runs + other.runs, value.add(other.value)); }
    }
}
