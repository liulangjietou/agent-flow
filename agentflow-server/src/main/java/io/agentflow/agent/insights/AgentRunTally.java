package io.agentflow.agent.insights;

import io.agentflow.agent.AgentExecutionUsage;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 逐条累计一组运行；未完成的运行只计数，不进入成功率、耗时或用量样本。
 * @author owlzhangfq@gmail.com
 */
final class AgentRunTally {
    static final String UNFINISHED = "IN_PROGRESS";
    static final String REPORTED = "REPORTED";
    static final String INVALID = "INVALID";
    private static final String SUCCEEDED = "SUCCEEDED";
    private static final int PERCENTILE = 95;
    private final List<Long> execution = new ArrayList<>();
    private final List<Long> queue = new ArrayList<>();
    private final Map<String, Long> failures = new TreeMap<>();
    private long runs, succeeded, failed, unfinished, reported, notReported, invalid, reasoningKnown;
    private long input, output, total, reasoning;

    /** 排队耗时在开始执行时已经确定，未完成的运行同样有效。 */
    void add(AgentExecutionUsage usage) {
        runs++;
        if (usage.queueMillis() != null) queue.add(usage.queueMillis());
        if (UNFINISHED.equals(usage.outcome())) { unfinished++; return; }
        if (SUCCEEDED.equals(usage.outcome())) succeeded++;
        else { failed++; failures.merge(usage.outcome(), 1L, Long::sum); }
        if (usage.executionMillis() != null) execution.add(usage.executionMillis());
        if (!REPORTED.equals(usage.usageStatus())) { if (INVALID.equals(usage.usageStatus())) invalid++; else notReported++; }
        else if (usage.inputTokens() == null || usage.outputTokens() == null || usage.totalTokens() == null) invalid++;
        else {
            reported++;
            input = Math.addExact(input, usage.inputTokens()); output = Math.addExact(output, usage.outputTokens()); total = Math.addExact(total, usage.totalTokens());
            if (usage.reasoningTokens() != null) { reasoningKnown++; reasoning = Math.addExact(reasoning, usage.reasoningTokens()); }
        }
    }

    AgentInsightsReport.Statistics result() {
        boolean known = reported > 0;
        return new AgentInsightsReport.Statistics(runs, succeeded, failed, unfinished, percentage(succeeded, succeeded + failed), Collections.unmodifiableMap(failures),
                percentile(execution), execution.size(), percentile(queue), queue.size(), reported, notReported, invalid,
                known ? input : null, known ? output : null, known ? total : null, reasoningKnown > 0 ? reasoning : null, reasoningKnown);
    }

    /** 没有样本时比例未知，不返回零。 */
    static BigDecimal percentage(long part, long whole) {
        return whole == 0 ? null : BigDecimal.valueOf(part * 100).divide(BigDecimal.valueOf(whole), 1, RoundingMode.HALF_UP);
    }

    /** 最近秩法，与离线评测脚本相同：取第 ⌈0.95n⌉ 个样本，不插值。 */
    private static Long percentile(List<Long> samples) {
        if (samples.isEmpty()) return null;
        Collections.sort(samples);
        return samples.get((PERCENTILE * samples.size() + 99) / 100 - 1);
    }
}
