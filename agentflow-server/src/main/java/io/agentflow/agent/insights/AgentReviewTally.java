package io.agentflow.agent.insights;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.agent.AgentExecutionUsage;
import java.util.HashMap;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

/**
 * 累计一种用途的人工复核；只比较模型原文与人工最终采用的值，不保留正文。
 * @author owlzhangfq@gmail.com
 */
final class AgentReviewTally {
    private long adopted, dismissed, awaiting, compared, modified, confirmed, unchanged;

    /** 采纳后的正文缺失时只计采纳，不推断是否修改过。 */
    void add(AgentExecutionUsage.Kind kind, String status, JsonNode state) {
        switch (status) {
            case "COMPLETED" -> awaiting++;
            case "DISMISSED" -> dismissed++;
            case "ADOPTED", "CONFIRMED" -> {
                adopted++;
                if (state == null) return;
                if (kind == AgentExecutionUsage.Kind.SUMMARY) summary(state);
                else fields(state, kind == AgentExecutionUsage.Kind.INVOICE ? "field" : "targetId");
            }
            default -> { }
        }
    }

    boolean empty() { return adopted + dismissed + awaiting == 0; }

    AgentInsightsReport.Review result(AgentExecutionUsage.Kind kind) {
        long reviewed = adopted + dismissed;
        return new AgentInsightsReport.Review(kind, reviewed, adopted, dismissed, awaiting, AgentRunTally.percentage(adopted, reviewed),
                compared, modified, AgentRunTally.percentage(modified, compared), confirmed, unchanged, AgentRunTally.percentage(unchanged, confirmed));
    }

    private void summary(JsonNode state) {
        var accepted = state.at("/review/acceptedText"); var claims = state.at("/suggestion/claims");
        if (!accepted.isTextual() || !claims.isArray()) return;
        compared++;
        String original = StreamSupport.stream(claims.spliterator(), false).map(claim -> claim.path("text").asText()).collect(Collectors.joining("\n"));
        if (!original.equals(accepted.textValue())) modified++;
    }

    /** 没有勾选的建议不说明对错，只比较人工确认采用的字段。 */
    private void fields(JsonNode state, String key) {
        var original = new HashMap<String, JsonNode>();
        state.at("/suggestion/proposals").forEach(proposal -> original.put(proposal.path(key).asText(), proposal.path("value")));
        long total = 0, same = 0;
        for (var selected : state.at("/review/selected")) {
            if (!original.containsKey(selected.path(key).asText())) continue;
            total++;
            if (equal(original.get(selected.path(key).asText()), selected.path("value"))) same++;
        }
        if (total == 0) return;
        compared++; confirmed += total; unchanged += same;
        if (same < total) modified++;
    }

    /** 同一金额的不同数字写法不算修改；其余类型逐值比较。 */
    private static boolean equal(JsonNode original, JsonNode selected) {
        return original.isNumber() && selected.isNumber() ? original.decimalValue().compareTo(selected.decimalValue()) == 0 : original.equals(selected);
    }
}
