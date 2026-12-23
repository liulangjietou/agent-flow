package io.agentflow.agent.insights;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentflow.agent.AgentExecutionUsage.Kind;
import org.junit.jupiter.api.Test;

/**
 * 修改率与字段一致率只来自人工实际采用的值。
 * @author owlzhangfq@gmail.com
 */
class AgentReviewTallyTest {
    private final AgentReviewTally tally = new AgentReviewTally();

    @Test
    void invoiceFieldsCompareOnlyConfirmedSelections() throws Exception {
        tally.add(Kind.INVOICE, "CONFIRMED", state("""
                {"suggestion":{"proposals":[{"field":"INVOICE_NUMBER","value":"001"},{"field":"GROSS_AMOUNT","value":"10.00"},{"field":"SELLER_NAME","value":"甲"}]},
                 "review":{"selected":[{"field":"INVOICE_NUMBER","value":"001"},{"field":"GROSS_AMOUNT","value":"10.50"}]}}"""));
        tally.add(Kind.INVOICE, "CONFIRMED", state("""
                {"suggestion":{"proposals":[{"field":"INVOICE_NUMBER","value":"002"}]},"review":{"selected":[{"field":"INVOICE_NUMBER","value":"002"}]}}"""));
        var result = tally.result(Kind.INVOICE);
        assertThat(result.confirmedFields()).isEqualTo(3);
        assertThat(result.unchangedFields()).isEqualTo(2);
        assertThat(result.modifiedRuns()).isEqualTo(1);
        assertThat(result.modificationRatePercent()).isEqualByComparingTo("50");
        assertThat(result.fieldAgreementPercent()).isEqualByComparingTo("66.7");
    }

    @Test
    void adoptionWithoutComparableTextNeverCountsAsUnmodified() throws Exception {
        tally.add(Kind.EXPENSE_RISK, "ADOPTED", null);
        tally.add(Kind.EXPENSE_RISK, "FAILED", null);
        tally.add(Kind.EXPENSE_RISK, "RUNNING", null);
        var result = tally.result(Kind.EXPENSE_RISK);
        assertThat(result.reviewed()).isEqualTo(1);
        assertThat(result.adoptionRatePercent()).isEqualByComparingTo("100");
        assertThat(result.comparedRuns()).isZero();
        assertThat(result.modificationRatePercent()).isNull();
        assertThat(result.fieldAgreementPercent()).isNull();
    }

    private static JsonNode state(String value) throws Exception { return new ObjectMapper().readTree(value); }
}
