package io.agentflow.agent.insights;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.agent.AgentExecutionUsage;
import io.agentflow.agent.AgentExecutionUsage.Kind;
import io.agentflow.auth.AuthService;
import io.agentflow.common.JsonUtil;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * 租户级运行统计的完整性、分母、成本与隔离；全部为合成数据，不调用模型。每个用例使用独立日期。
 * @author owlzhangfq@gmail.com
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${AGENTFLOW_AGENT_TEST_URL:jdbc:h2:mem:agent-insights;DB_CLOSE_DELAY=-1}",
        "spring.datasource.username=${AGENTFLOW_AGENT_TEST_USER:sa}",
        "spring.datasource.password=${AGENTFLOW_AGENT_TEST_PASSWORD:}",
        "spring.datasource.driver-class-name=${AGENTFLOW_AGENT_TEST_DRIVER:org.h2.Driver}",
        "agentflow.auth.demo-enabled=true"})
@AutoConfigureMockMvc
class AgentInsightsIntegrationTest {
    private static final String BOOK = """
            {"prices":[
              {"provider":"local","model":"model-a","version":"2026-h1","currency":"CNY","valid_from":"2026-01-01T00:00:00Z","valid_until":"2026-07-01T00:00:00Z","input_per_million":"1","output_per_million":"2"},
              {"provider":"local","model":"model-b","version":"2026-usd","currency":"USD","valid_from":"2026-01-01T00:00:00Z","valid_until":"2026-07-01T00:00:00Z","input_per_million":"3","output_per_million":"4","reasoning_per_million":"5"}]}
            """;
    @TempDir static Path directory;
    @Autowired MockMvc mvc;
    @Autowired AuthService auth;
    @Autowired JsonUtil json;
    @Autowired JdbcTemplate jdbc;

    @DynamicPropertySource
    static void pricebook(DynamicPropertyRegistry registry) { registry.add("agentflow.agent-insights.pricebook-file", () -> directory.resolve("prices.json").toString()); }

    @BeforeEach
    void prices() throws Exception { Files.writeString(directory.resolve("prices.json"), BOOK); }

    @Test
    void aggregatesEveryRunBeyondTheListLimitAndOnlyForTheCurrentTenant() throws Exception {
        // 全部使用同一记录时间，分页只能依靠运行编号继续，超过一页也不能重复或遗漏。
        Instant at = Instant.parse("2026-03-02T08:00:00Z");
        for (int index = 1; index <= 1200; index++) usage("demo", at, Kind.INVOICE, UUID.randomUUID(), "SUCCEEDED", "model-a", (long) index, "REPORTED", 100L, 10L, 110L, 0L, 0L);
        usage("other", at, Kind.INVOICE, UUID.randomUUID(), "MODEL_TIMEOUT", "foreign-model", 9_999_999L, "REPORTED", 7L, 7L, 14L, 0L, 0L);
        usage("demo", at.minusSeconds(86_400), Kind.INVOICE, UUID.randomUUID(), "MODEL_TIMEOUT", "model-a", 1L, "NOT_REPORTED", null, null, null, null, null);
        var body = report("?from=2026-03-02&to=2026-03-02");
        var total = body.path("total");
        assertThat(total.path("runs").asLong()).isEqualTo(1200);
        assertThat(total.path("successRatePercent").decimalValue()).isEqualByComparingTo("100");
        assertThat(total.path("executionP95Millis").asLong()).isEqualTo(1140);
        assertThat(total.path("executionSamples").asLong()).isEqualTo(1200);
        assertThat(total.path("totalTokens").asLong()).isEqualTo(132_000);
        assertThat(body.path("costs")).hasSize(1);
        assertThat(body.at("/costs/0/runs").asLong()).isEqualTo(1200);
        assertThat(new java.math.BigDecimal(body.at("/costs/0/amount").textValue())).isEqualByComparingTo("0.144");
        assertThat(body.at("/costs/0/currency").asText()).isEqualTo("CNY");
        assertThat(body.toString()).doesNotContain("foreign-model", "alice", "runId", "subjectId", "promptVersion");
    }

    @Test
    void separatesFailuresUnfinishedRunsAndUnknownUsageInsteadOfTreatingThemAsZero() throws Exception {
        Instant at = Instant.parse("2026-03-10T08:00:00Z");
        usage("demo", at, Kind.DRAFT, UUID.randomUUID(), "SUCCEEDED", "model-b", 100L, "REPORTED", 100L, 50L, 190L, 40L, 40L);
        usage("demo", at, Kind.DRAFT, UUID.randomUUID(), "INVALID_MODEL_OUTPUT", "model-b", 200L, "REPORTED", 100L, 50L, 150L, 20L, 0L);
        usage("demo", at, Kind.DRAFT, UUID.randomUUID(), "MODEL_TIMEOUT", null, 300L, "NOT_REPORTED", null, null, null, null, null);
        usage("demo", at, Kind.DRAFT, UUID.randomUUID(), "SUCCEEDED", "model-b", 400L, "INVALID", null, null, null, null, null);
        usage("demo", at, Kind.DRAFT, UUID.randomUUID(), "SUCCEEDED", "model-c", 500L, "REPORTED", 1L, 1L, 2L, 0L, 0L);
        usage("demo", at, Kind.DRAFT, UUID.randomUUID(), "SUCCEEDED", "model-b", 600L, "REPORTED", 1L, 1L, 9L, null, null);
        usage("demo", at, Kind.DRAFT, UUID.randomUUID(), "IN_PROGRESS", null, null, "NOT_REPORTED", null, null, null, null, null);
        var body = report("?from=2026-03-10&to=2026-03-10&kind=DRAFT"); var total = body.path("total");
        assertThat(List.of(total.path("runs").asLong(), total.path("succeeded").asLong(), total.path("failed").asLong(), total.path("unfinished").asLong())).containsExactly(7L, 4L, 2L, 1L);
        assertThat(total.path("successRatePercent").decimalValue()).isEqualByComparingTo("66.7");
        assertThat(total.path("failures")).isEqualTo(json.read("{\"INVALID_MODEL_OUTPUT\":1,\"MODEL_TIMEOUT\":1}", JsonNode.class));
        assertThat(List.of(total.path("reportedRuns").asLong(), total.path("notReportedRuns").asLong(), total.path("invalidUsageRuns").asLong())).containsExactly(4L, 1L, 1L);
        assertThat(total.path("executionSamples").asLong()).isEqualTo(6);
        assertThat(total.path("queueSamples").asLong()).isEqualTo(7);
        assertThat(total.path("reasoningTokens").asLong()).isEqualTo(60);
        assertThat(total.path("reasoningKnownRuns").asLong()).isEqualTo(3);
        // 失败但已返回用量的运行同样计费；单独列出的推理按自己的单价计算。
        assertThat(body.path("costs")).hasSize(1);
        assertThat(body.at("/costs/0/currency").asText()).isEqualTo("USD");
        assertThat(body.at("/costs/0/runs").asLong()).isEqualTo(2);
        assertThat(new java.math.BigDecimal(body.at("/costs/0/amount").textValue())).isEqualByComparingTo("0.0012");
        assertThat(body.path("unpriced")).isEqualTo(json.read("{\"USAGE_NOT_REPORTED\":1,\"USAGE_INVALID\":1,\"USAGE_TOTAL_UNEXPLAINED\":1,\"PRICE_NOT_FOUND\":1}", JsonNode.class));
        assertThat(body.path("unattributedRuns").asLong()).isEqualTo(2);
        var filtered = report("?from=2026-03-10&to=2026-03-10&providerId=local&modelVersion=model-c");
        assertThat(filtered.at("/total/runs").asLong()).isEqualTo(1);
        assertThat(filtered.path("models")).hasSize(2);
        assertThat(filtered.path("unattributedRuns").asLong()).isEqualTo(2);
    }

    @Test
    void reviewRatesUseOnlyRecordedHumanDecisions() throws Exception {
        Instant at = Instant.parse("2026-03-20T08:00:00Z"); String application = application();
        String claims = "\"suggestion\":{\"claims\":[{\"text\":\"第一条\"},{\"text\":\"第二条\"}]}";
        summary(application, at, "ADOPTED", 4, "{" + claims + ",\"review\":{\"acceptedText\":\"第一条\\n第二条\"}}");
        summary(application, at, "ADOPTED", 4, "{" + claims + ",\"review\":{\"acceptedText\":\"人工改写\"}}");
        summary(application, at, "DISMISSED", 4, "{" + claims + ",\"review\":{}}");
        summary(application, at, "COMPLETED", 3, "{" + claims + "}");
        UUID draft = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_draft_assist_run(id,tenant_id,application_id,application_version,status,version,context_json,state_json,created_at) VALUES(?,'demo',?,1,'ADOPTED',4,'{}',?,?)",
                draft.toString(), application, "{\"suggestion\":{\"proposals\":[{\"targetId\":\"amount\",\"value\":100},{\"targetId\":\"city\",\"value\":\"上海\"},{\"targetId\":\"note\",\"value\":\"未勾选\"}]},"
                        + "\"review\":{\"selected\":[{\"targetId\":\"amount\",\"value\":100.00},{\"targetId\":\"city\",\"value\":\"北京\"}]}}", at.atOffset(ZoneOffset.UTC));
        usage("demo", at, Kind.DRAFT, draft, "SUCCEEDED", "model-a", 1L, "NOT_REPORTED", null, null, null, null, null);
        var body = report("?from=2026-03-20&to=2026-03-20"); var reviews = body.path("reviews");
        assertThat(reviews).hasSize(2);
        var summary = reviews.get(0);
        assertThat(summary.path("kind").asText()).isEqualTo("SUMMARY");
        assertThat(List.of(summary.path("reviewed").asLong(), summary.path("adopted").asLong(), summary.path("awaitingReview").asLong(), summary.path("comparedRuns").asLong(), summary.path("modifiedRuns").asLong()))
                .containsExactly(3L, 2L, 1L, 2L, 1L);
        assertThat(summary.path("adoptionRatePercent").decimalValue()).isEqualByComparingTo("66.7");
        assertThat(summary.path("modificationRatePercent").decimalValue()).isEqualByComparingTo("50");
        assertThat(summary.path("fieldAgreementPercent").isNull()).isTrue();
        assertThat(reviews.get(1).path("confirmedFields").asLong()).isEqualTo(2);
        assertThat(reviews.get(1).path("fieldAgreementPercent").decimalValue()).isEqualByComparingTo("50");
        assertThat(body.toString()).doesNotContain("第一条", "人工改写", "上海", "北京");
    }

    @Test
    void emptyRangeInvalidPricesAndUnauthorizedReadersStayExplicit() throws Exception {
        var empty = report("?from=2025-01-01&to=2025-01-02");
        assertThat(empty.at("/total/runs").asLong()).isZero();
        for (String field : List.of("successRatePercent", "executionP95Millis", "queueP95Millis", "totalTokens", "reasoningTokens")) assertThat(empty.path("total").path(field).isNull()).as(field).isTrue();
        assertThat(empty.path("reviews")).isEmpty();
        Files.writeString(directory.resolve("prices.json"), BOOK.replace("\"1\"", "1"));
        usage("demo", Instant.parse("2026-03-28T08:00:00Z"), Kind.SUMMARY, UUID.randomUUID(), "SUCCEEDED", "model-a", 1L, "REPORTED", 1L, 1L, 2L, 0L, 0L);
        var invalid = report("?from=2026-03-28&to=2026-03-28");
        assertThat(invalid.path("priceStatus").asText()).isEqualTo("INVALID");
        assertThat(invalid.path("costs")).isEmpty();
        assertThat(invalid.at("/unpriced/PRICEBOOK_MISSING").asLong()).isEqualTo(1);
        for (String user : List.of("alice", "finance", "manager")) assertThat(read("", user).getStatus()).as(user).isEqualTo(403);
        for (String query : List.of("?tenantId=other", "?kind=ALL", "?modelVersion=model-a", "?from=2026-03-02&to=2026-03-01", "?from=2024-01-01&to=2026-03-01", "?from=2026-03-01&from=2026-03-02", "?providerId=")) {
            assertThat(read(query, "admin").getStatus()).as(query).isEqualTo(400);
        }
    }

    private JsonNode report(String query) throws Exception {
        var response = read(query, "admin"); assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        return json.read(response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8), JsonNode.class);
    }
    private org.springframework.mock.web.MockHttpServletResponse read(String query, String user) throws Exception {
        return mvc.perform(get("/api/v1/operations/agent-usage" + query).header("Authorization", "Bearer " + auth.login("demo", user, "demo").token())).andReturn().getResponse();
    }
    private void usage(String tenant, Instant at, Kind kind, UUID run, String outcome, String model, Long millis, String status, Long input, Long output, Long total, Long reasoning, Long outside) {
        var value = new AgentExecutionUsage(run, kind, UUID.randomUUID(), at.minusMillis(5), at, millis == null ? null : at.plusMillis(millis), 5L, millis, outcome,
                model == null ? null : "local", model, model == null ? null : "prompt-v1", status, input, output, total, reasoning, outside);
        jdbc.update("INSERT INTO agent_execution_usage(tenant_id,run_id,kind,owner_id,subject_id,state_json,recorded_at) VALUES(?,?,?,'alice',?,?,?)",
                tenant, run.toString(), kind.name(), value.subjectId().toString(), json.write(value), at.atOffset(ZoneOffset.UTC));
    }
    private void summary(String application, Instant at, String status, int version, String state) {
        UUID run = UUID.randomUUID();
        jdbc.update("INSERT INTO agent_assist_run(id,tenant_id,application_id,application_version,round_no,status,version,context_json,state_json,created_at) VALUES(?,'demo',?,1,1,?,?,'{}',?,?)",
                run.toString(), application, status, version, state, at.atOffset(ZoneOffset.UTC));
        usage("demo", at, Kind.SUMMARY, run, "SUCCEEDED", "model-a", 1L, "NOT_REPORTED", null, null, null, null, null);
    }
    private String application() {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO approval_application(id,tenant_id,business_no,process_key,definition_version,created_by,title,payload_json,status,round_no,version) VALUES(?,'demo',?,'expense-approval',1,'alice','统计样例','{}','DRAFT',0,1)",
                id, "INSIGHTS-" + id);
        return id;
    }
}
