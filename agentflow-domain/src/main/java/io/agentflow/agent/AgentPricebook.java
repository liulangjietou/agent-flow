package io.agentflow.agent;

import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.apache.commons.lang3.StringUtils;

/**
 * 按生效期保存的模型价格；只用供应商明确返回的用量估算，缺少任何依据都给出原因而不是零。
 * 口径与 scripts/evaluate-expense-agent.py 的 price_case 一致。
 * @author owlzhangfq@gmail.com
 */
public record AgentPricebook(List<Price> prices) {
    private static final int PER_MILLION_SCALE = 6;

    /** 同一提供方和模型的生效期不能重叠，否则同一次运行会有两个价格。 */
    public AgentPricebook {
        prices = List.copyOf(prices);
        for (int left = 0; left < prices.size(); left++) {
            for (int right = left + 1; right < prices.size(); right++) if (prices.get(left).overlaps(prices.get(right))) throw invalid();
        }
    }

    /** 估算一次已结束的运行；价格按开始执行的时间匹配。 */
    public Result estimate(Consumption usage) {
        var unexplained = usage.unexplained();
        if (unexplained != null) return Result.unknown(unexplained);
        if (prices.isEmpty()) return Result.unknown(Unpriced.PRICEBOOK_MISSING);
        var match = prices.stream().filter(price -> price.applies(usage)).findFirst();
        if (match.isEmpty()) return Result.unknown(Unpriced.PRICE_NOT_FOUND);
        var price = match.get();
        var amount = price.inputPerMillion().multiply(BigDecimal.valueOf(usage.input())).add(price.outputPerMillion().multiply(BigDecimal.valueOf(usage.output())));
        // 已计入输出的推理按输出计价一次；单独列出的部分必须有明确单价，不套用输出价格。
        if (usage.reasoningOutsideOutput() != null && usage.reasoningOutsideOutput() > 0) {
            if (price.reasoningPerMillion() == null) return Result.unknown(Unpriced.REASONING_PRICE_MISSING);
            amount = amount.add(price.reasoningPerMillion().multiply(BigDecimal.valueOf(usage.reasoningOutsideOutput())));
        }
        return new Result(new Cost(amount.movePointLeft(PER_MILLION_SCALE), price.currency(), price.version()), null);
    }

    private static DomainException invalid() { return new DomainException(ErrorCode.INVALID_AGENT_PRICEBOOK, "Agent price version is incomplete or overlaps"); }

    /**
     * 一个价格版本；生效期左闭右开，单位为每百万 Token。
     * @author owlzhangfq@gmail.com
     */
    public record Price(String provider, String model, String version, String currency, Instant validFrom, Instant validUntil,
                        BigDecimal inputPerMillion, BigDecimal outputPerMillion, BigDecimal reasoningPerMillion) {
        public Price {
            if (StringUtils.isAnyBlank(provider, model, version, currency) || validFrom == null || validUntil == null || !validFrom.isBefore(validUntil)
                    || inputPerMillion == null || inputPerMillion.signum() < 0 || outputPerMillion == null || outputPerMillion.signum() < 0
                    || reasoningPerMillion != null && reasoningPerMillion.signum() < 0) throw invalid();
        }
        private boolean overlaps(Price other) {
            return provider.equals(other.provider) && model.equals(other.model) && validFrom.isBefore(other.validUntil) && other.validFrom.isBefore(validUntil);
        }
        private boolean applies(Consumption usage) {
            return provider.equals(usage.provider()) && model.equals(usage.model()) && !usage.startedAt().isBefore(validFrom) && usage.startedAt().isBefore(validUntil);
        }
    }

    /**
     * 供应商回执中的用量；空值表示未返回，不能当作零。
     * @author owlzhangfq@gmail.com
     */
    public record Consumption(String provider, String model, Instant startedAt, Long input, Long output, Long total, Long reasoning, Long reasoningOutsideOutput) {
        public Consumption { Objects.requireNonNull(startedAt); }
        /** 合计必须等于输入、输出与单独列出的推理量之和；推理是否计入输出不明时不猜测。 */
        private Unpriced unexplained() {
            if (input == null || output == null || total == null) return Unpriced.USAGE_NOT_REPORTED;
            long outside = total - input - output;
            if ((reasoningOutsideOutput == null ? 0 : reasoningOutsideOutput) != outside
                    || reasoning != null && (reasoning < outside || reasoning > outside + output)) return Unpriced.USAGE_TOTAL_UNEXPLAINED;
            return null;
        }
    }

    /**
     * 不能估算成本的原因。
     * @author owlzhangfq@gmail.com
     */
    public enum Unpriced { USAGE_NOT_REPORTED, USAGE_INVALID, USAGE_TOTAL_UNEXPLAINED, PRICEBOOK_MISSING, PRICE_NOT_FOUND, REASONING_PRICE_MISSING }

    /**
     * 单次估算金额及其依据的价格版本。
     * @author owlzhangfq@gmail.com
     */
    public record Cost(BigDecimal amount, String currency, String priceVersion) { }

    /**
     * 金额与原因只有一个有值。
     * @author owlzhangfq@gmail.com
     */
    public record Result(Cost cost, Unpriced reason) {
        private static Result unknown(Unpriced reason) { return new Result(null, reason); }
    }
}
