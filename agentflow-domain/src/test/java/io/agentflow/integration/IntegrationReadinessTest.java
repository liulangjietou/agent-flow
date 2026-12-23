package io.agentflow.integration;

import static io.agentflow.integration.IntegrationReadiness.State.FAILED;
import static io.agentflow.integration.IntegrationReadiness.State.NOT_CONFIGURED;
import static io.agentflow.integration.IntegrationReadiness.State.RUNNING;
import static io.agentflow.integration.IntegrationReadiness.State.SAVED;
import static io.agentflow.integration.IntegrationReadiness.State.VERIFIED;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * 保存、运行和真实结果分别判断。
 * @author owlzhangfq@gmail.com
 */
class IntegrationReadinessTest {
    private static final Instant EARLIER = Instant.parse("2026-12-24T00:00:00Z"), LATER = EARLIER.plusSeconds(1);

    @Test
    void onlyRealResultsVerifyARunningIntegration() {
        assertThat(IntegrationReadiness.of(false, false, null, null)).isEqualTo(NOT_CONFIGURED);
        assertThat(IntegrationReadiness.of(true, false, null, null)).isEqualTo(SAVED);
        assertThat(IntegrationReadiness.of(true, true, null, null)).isEqualTo(RUNNING);
        assertThat(IntegrationReadiness.of(true, true, EARLIER, null)).isEqualTo(VERIFIED);
        assertThat(IntegrationReadiness.of(true, true, EARLIER, LATER)).isEqualTo(FAILED);
        assertThat(IntegrationReadiness.of(true, true, LATER, EARLIER)).isEqualTo(VERIFIED);
        assertThat(IntegrationReadiness.of(true, true, null, LATER)).isEqualTo(FAILED);
    }

    @Test
    void oldSuccessDoesNotVerifyADisabledIntegration() {
        assertThat(IntegrationReadiness.of(true, false, LATER, null)).isEqualTo(SAVED);
        assertThat(IntegrationReadiness.of(false, false, LATER, null)).isEqualTo(NOT_CONFIGURED);
    }
}
