package io.agentflow.agent;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 用量不会泄漏到下一运行；业务校验失败与传输成功分别记录，持久化失败不重发模型。
 * @author owlzhangfq@gmail.com
 */
class AgentExecutionTelemetryTest {
    @Test void reportedZeroIsKeptAndThreadScopeDoesNotLeakToNextRun() {
        var repository = repository(); var telemetry = new AgentExecutionTelemetry(repository);
        telemetry.execute("tenant", "alice", AgentExecutionUsage.Kind.PRECHECK_EXPLANATION, UUID.randomUUID(), Instant.now(), () -> {
            AgentExecutionTelemetry.received("v1", new OpenAiTextClient.Reply("provider", "model", JsonNodeFactory.instance.objectNode(),
                    new OpenAiTextClient.Usage(OpenAiTextClient.UsageStatus.REPORTED, 0L, 0L, 0L))); return "result";
        });
        var first = ArgumentCaptor.forClass(AgentExecutionUsage.class); verify(repository).finish(eq("tenant"), first.capture());
        assertThat(first.getValue().totalTokens()).isZero(); assertThat(first.getValue().outcome()).isEqualTo("SUCCEEDED");
        var second = repository();
        new AgentExecutionTelemetry(second).execute("tenant", "alice", AgentExecutionUsage.Kind.DRAFT, UUID.randomUUID(), Instant.now(), () -> "result");
        var next = ArgumentCaptor.forClass(AgentExecutionUsage.class); verify(second).finish(eq("tenant"), next.capture());
        assertThat(next.getValue().totalTokens()).isNull(); assertThat(next.getValue().providerId()).isNull();
        assertThat(next.getValue().usageStatus()).isEqualTo("NOT_REPORTED");
    }

    @Test void invalidBusinessOutputDoesNotLoseProviderReportedUsage() {
        var repository = repository(); var telemetry = new AgentExecutionTelemetry(repository);
        assertThatThrownBy(() -> telemetry.execute("tenant", "alice", AgentExecutionUsage.Kind.DRAFT, UUID.randomUUID(), Instant.now(), () -> {
            AgentExecutionTelemetry.received("v1", new OpenAiTextClient.Reply("provider", "model", JsonNodeFactory.instance.objectNode(),
                    new OpenAiTextClient.Usage(OpenAiTextClient.UsageStatus.REPORTED, 3L, 4L, 7L)));
            throw new AssistModelPort.ModelFailure(AssistRun.Failure.INVALID_MODEL_OUTPUT);
        })).isInstanceOf(AssistModelPort.ModelFailure.class);
        var saved = ArgumentCaptor.forClass(AgentExecutionUsage.class); verify(repository).finish(eq("tenant"), saved.capture());
        assertThat(saved.getValue().outcome()).isEqualTo("INVALID_MODEL_OUTPUT"); assertThat(saved.getValue().totalTokens()).isEqualTo(7);
    }

    @Test void reasoningOutsideOutputIsRecordedOnceInTheObservationAndMetrics() {
        var repository = repository(); var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        new AgentExecutionTelemetry(repository, meters, null, null).execute("tenant", "alice", AgentExecutionUsage.Kind.HANDLING, UUID.randomUUID(), Instant.now(), () -> {
            AgentExecutionTelemetry.received("v1", "provider", "model", new OpenAiTextClient.Usage(OpenAiTextClient.UsageStatus.REPORTED, 100L, 50L, 230L, 80L, 80L));
            AgentExecutionTelemetry.received("v1", "provider", "model", new OpenAiTextClient.Usage(OpenAiTextClient.UsageStatus.REPORTED, 120L, 40L, 160L, 10L, 0L));
            return "result";
        });
        var saved = ArgumentCaptor.forClass(AgentExecutionUsage.class); verify(repository).finish(eq("tenant"), saved.capture());
        assertThat(saved.getValue().totalTokens()).isEqualTo(390); assertThat(saved.getValue().reasoningTokens()).isEqualTo(90);
        assertThat(saved.getValue().reasoningOutsideOutput()).isEqualTo(80);
        // 三个方向之和等于供应商总计；已计入输出的推理不重复统计。
        assertThat(tokens(meters, "input")).isEqualTo(220); assertThat(tokens(meters, "output")).isEqualTo(90); assertThat(tokens(meters, "reasoning")).isEqualTo(80);
    }

    private static double tokens(io.micrometer.core.instrument.MeterRegistry meters, String direction) {
        return meters.get("agentflow.agent.tokens").tag("kind", "HANDLING").tag("direction", direction).counter().count();
    }

    @Test void recordsWrittenBeforeTheReasoningDetailRemainReadable() {
        var json = new io.agentflow.common.JsonUtil(new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                .disable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES));
        var old = json.read("{\"runId\":\"" + UUID.randomUUID() + "\",\"kind\":\"SUMMARY\",\"usageStatus\":\"REPORTED\",\"inputTokens\":100,\"outputTokens\":50,\"totalTokens\":230}", AgentExecutionUsage.class);
        assertThat(old.totalTokens()).isEqualTo(230); assertThat(old.reasoningTokens()).isNull(); assertThat(old.reasoningOutsideOutput()).isNull();
    }

    @Test void observationWriteFailureDoesNotReplaceSuccessfulBusinessResult() {
        var repository = repository(); doThrow(new IllegalStateException("database unavailable")).when(repository).finish(any(), any());
        assertThat(new AgentExecutionTelemetry(repository).execute("tenant", "alice", AgentExecutionUsage.Kind.DRAFT, UUID.randomUUID(), Instant.now(), () -> "only call")).isEqualTo("only call");
    }

    private static AgentUsageRepository repository() {
        var repository = mock(AgentUsageRepository.class);
        when(repository.begin(any(), any(), any(), any(), any())).thenAnswer(call -> {
            Instant start = call.getArgument(4);
            return new AgentExecutionUsage(call.getArgument(3), call.getArgument(2), UUID.randomUUID(), start.minusSeconds(2), start,
                    null, 2000L, null, "IN_PROGRESS", null, null, null, "NOT_REPORTED", null, null, null);
        });
        return repository;
    }
}
