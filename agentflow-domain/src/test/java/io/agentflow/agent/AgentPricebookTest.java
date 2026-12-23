package io.agentflow.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.agentflow.common.DomainException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 成本只按已报告用量和生效价格估算，缺少依据时必须说明原因。
 * @author owlzhangfq@gmail.com
 */
class AgentPricebookTest {
    private static final Instant JANUARY = Instant.parse("2026-01-01T00:00:00Z"), JULY = Instant.parse("2026-07-01T00:00:00Z"), DECEMBER = Instant.parse("2026-12-01T00:00:00Z");

    @Test
    void pricesFollowTheVersionInForceWhenTheRunStarted() {
        var book = new AgentPricebook(List.of(price("v1", JANUARY, JULY, "1", "2", null), price("v2", JULY, DECEMBER, "3", "4", null)));
        assertThat(book.estimate(usage(JULY.minusMillis(1), 1_000_000L, 500_000L, 1_500_000L, null, null)).cost()).isEqualTo(new AgentPricebook.Cost(new BigDecimal("2.000000"), "CNY", "v1"));
        assertThat(book.estimate(usage(JULY, 1L, 0L, 1L, 0L, 0L)).cost()).isEqualTo(new AgentPricebook.Cost(new BigDecimal("0.000003"), "CNY", "v2"));
        assertThat(book.estimate(usage(DECEMBER, 1L, 1L, 2L, 0L, 0L)).reason()).isEqualTo(AgentPricebook.Unpriced.PRICE_NOT_FOUND);
    }

    @Test
    void reasoningIsChargedOnceAndNeedsItsOwnPriceWhenListedSeparately() {
        var without = new AgentPricebook(List.of(price("v1", JANUARY, JULY, "1", "2", null)));
        var separate = new AgentPricebook(List.of(price("v1", JANUARY, JULY, "1", "2", "5")));
        assertThat(without.estimate(usage(JANUARY, 100L, 50L, 150L, 40L, 0L)).cost().amount()).isEqualByComparingTo("0.0002");
        assertThat(without.estimate(usage(JANUARY, 100L, 50L, 190L, 40L, 40L)).reason()).isEqualTo(AgentPricebook.Unpriced.REASONING_PRICE_MISSING);
        assertThat(separate.estimate(usage(JANUARY, 100L, 50L, 190L, 40L, 40L)).cost().amount()).isEqualByComparingTo("0.0004");
    }

    @Test
    void missingOrUnexplainedUsageIsNeverPricedAsZero() {
        var book = new AgentPricebook(List.of(price("v1", JANUARY, JULY, "1", "2", "5")));
        assertThat(book.estimate(usage(JANUARY, null, null, null, null, null)).reason()).isEqualTo(AgentPricebook.Unpriced.USAGE_NOT_REPORTED);
        // 旧记录的合计多出一截却没有推理明细，不能猜测按哪个单价计算。
        assertThat(book.estimate(usage(JANUARY, 100L, 50L, 190L, null, null)).reason()).isEqualTo(AgentPricebook.Unpriced.USAGE_TOTAL_UNEXPLAINED);
        assertThat(book.estimate(usage(JANUARY, 100L, 50L, 190L, 10L, 40L)).reason()).isEqualTo(AgentPricebook.Unpriced.USAGE_TOTAL_UNEXPLAINED);
        assertThat(new AgentPricebook(List.of()).estimate(usage(JANUARY, 1L, 1L, 2L, 0L, 0L)).reason()).isEqualTo(AgentPricebook.Unpriced.PRICEBOOK_MISSING);
        assertThat(book.estimate(usage(JANUARY, 0L, 0L, 0L, 0L, 0L)).cost().amount()).isEqualByComparingTo("0");
    }

    @Test
    void overlappingOrIncompletePricesAreRejected() {
        assertThatThrownBy(() -> new AgentPricebook(List.of(price("v1", JANUARY, JULY, "1", "2", null), price("v2", JULY.minusSeconds(1), DECEMBER, "1", "2", null)))).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> price("v1", JULY, JULY, "1", "2", null)).isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> price("v1", JANUARY, JULY, "-1", "2", null)).isInstanceOf(DomainException.class);
    }

    private static AgentPricebook.Price price(String version, Instant from, Instant until, String input, String output, String reasoning) {
        return new AgentPricebook.Price("local", "model-a", version, "CNY", from, until, new BigDecimal(input), new BigDecimal(output), reasoning == null ? null : new BigDecimal(reasoning));
    }
    private static AgentPricebook.Consumption usage(Instant at, Long input, Long output, Long total, Long reasoning, Long outside) {
        return new AgentPricebook.Consumption("local", "model-a", at, input, output, total, reasoning, outside);
    }
}
