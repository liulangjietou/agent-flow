package io.agentflow.expense;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.agentflow.agent.*;
import io.agentflow.approval.model.Application;
import io.agentflow.approval.model.BusinessReference;
import io.agentflow.approval.repository.ApplicationRepository;
import io.agentflow.auth.AuthService;
import io.agentflow.common.Actor;
import io.agentflow.common.CurrentActor;
import io.agentflow.common.JsonUtil;
import io.agentflow.observability.DiagnosticContext;
import org.slf4j.MDC;
import io.agentflow.finance.FinanceGatewayConfiguration;
import io.agentflow.finance.Money;
import io.agentflow.organization.OrganizationAppointment;
import io.agentflow.organization.OrganizationService;
import io.agentflow.organization.OrganizationUnit;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import static io.agentflow.expense.ExpensePrecheckJob.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * 合成已持久预检到真实回环模型 HTTP 的消费者测试，不代表企业模型质量或财务联调。
 * @author owlzhangfq@gmail.com
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${AGENTFLOW_EXPLANATION_TEST_URL:jdbc:h2:mem:precheck-explanation;DB_CLOSE_DELAY=-1}",
        "spring.datasource.username=${AGENTFLOW_EXPLANATION_TEST_USER:sa}", "spring.datasource.password=${AGENTFLOW_EXPLANATION_TEST_PASSWORD:}",
        "spring.datasource.driver-class-name=${AGENTFLOW_EXPLANATION_TEST_DRIVER:org.h2.Driver}",
        "agentflow.auth.demo-enabled=true", "agentflow.assist.enabled=true", "agentflow.assist.worker-enabled=false",
        "agentflow.expense-agent.worker-enabled=false", "agentflow.invoices.extraction-worker-enabled=false", "agentflow.invoices.verification-worker-enabled=false",
        "agentflow.assist.model=synthetic-explanation", "agentflow.assist.timeout-seconds=2",
        "agentflow.finance-gateway.enabled=true", "agentflow.expenses.precheck-worker-enabled=false"})
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
class PrecheckExplanationIntegrationTest {
    private static final String ISSUE = "precheck:finding[0]";
    private static final AtomicInteger REQUESTS = new AtomicInteger();
    private static final AtomicReference<String> MODE = new AtomicReference<>("success");
    private static final AtomicReference<String> LAST_TRACE = new AtomicReference<>();
    private String lastRequestTrace;
    private static final AtomicReference<Runnable> DURING_AGENT = new AtomicReference<>();
    private static final AtomicReference<String> LAST_BODY = new AtomicReference<>();
    private static final java.util.concurrent.ExecutorService HTTP_THREADS = Executors.newFixedThreadPool(2);
    private static final HttpServer MODEL = server();
    private static final String ENDPOINT = "http://127.0.0.1:" + MODEL.getAddress().getPort() + "/v1/chat/completions";
    private static JsonUtil wire;
    private final List<UUID> queued = new ArrayList<>();
    private final Actor alice = new Actor("demo", "alice", Set.of("EMPLOYEE"));
    private UUID entity;
    private OrganizationAppointment appointment;
    @Autowired MockMvc mvc;
    @MockitoSpyBean AuthService auth;
    @Autowired JsonUtil json;
    @Autowired CurrentActor actors;
    @Autowired JdbcTemplate jdbc;
    @Autowired ApplicationRepository applications;
    @Autowired ExpenseReportRepository reports;
    @Autowired OrganizationService organization;
    @Autowired ExpensePrecheckService prechecks;
    @Autowired JdbcExpensePrecheckRepository jobs;
    @Autowired ExpensePrecheckObservations observations;
    @Autowired FinanceGatewayConfiguration finance;
    @Autowired PrecheckExplanationService service;
    @Autowired PrecheckExplanationWorker worker;
    @Autowired JdbcPrecheckExplanationRepository runs;
    @Autowired AssistConfiguration configuration;
    @Autowired ExpenseCorrectionRepository corrections;
    @Autowired ExpenseHandlingRepository handling;
    @Autowired AgentUsageRepository usage;
    @Autowired ExpenseAgentWorker agentWorker;
    @Autowired ExpenseAgentRepository agents;
    @Autowired HandlingReadService durableReads;
    @Autowired InvoiceWalletService invoiceWallet;
    @Autowired InvoiceExtractionService extraction;
    @Autowired InvoiceExtractionWorker extractionWorker;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    @MockitoSpyBean ExpensePolicyGuidanceService guidance;
    private static JdbcTemplate modelDatabase;
    private static final java.util.concurrent.atomic.AtomicBoolean PERSISTED_BEFORE_SEND = new java.util.concurrent.atomic.AtomicBoolean();

    @Test void handlingResumesOriginalStepsAndCorrectionVersionsWithoutSendingAgain() throws Exception {
        var report = report(); String root = handlingPath(report);
        var start = Map.of("applicationVersion", 1, "financialVersion", 1, "goal", "核对本次出差并补正");
        String key = UUID.randomUUID().toString();
        var task = command(root, "alice", start, key, 201);
        assertThat(command(root, "alice", start, key, 201)).isEqualTo(task);
        command(root, "alice", start, UUID.randomUUID().toString(), 409);
        String inspect = root + "/" + task.path("id").asText() + "/inspect";
        var readInput = Map.of("expectedVersion", 1, "tool", "EXPENSE"); String readKey = UUID.randomUUID().toString();
        var receipt = command(inspect, "alice", readInput, readKey, 200);
        assertThat(receipt.at("/task/steps/0/referenceId").asText()).isEqualTo(report.id().toString());
        assertThat(command(inspect, "alice", readInput, readKey, 200)).isEqualTo(receipt);
        var job = checked(report); UUID runId = queue(report, job); worker.poll();
        var before = query(root, "alice", 200).get(0);
        assertThat(before.path("steps")).hasSize(3);
        assertThat(before.path("status").asText()).isEqualTo("NEEDS_CONFIRMATION");
        int requests = REQUESTS.get(); worker.poll();
        // 用全新仓储实例读取原持久状态，模拟应用对象重建而不是重跑模型。
        var restored = new ExpenseHandlingRepository(io.agentflow.mybatis.MyBatisTestSupport.mapper(jdbc.getDataSource(),
                io.agentflow.agent.mapper.ExpenseHandlingMapper.class), json).find("demo", UUID.fromString(task.path("id").asText())).orElseThrow();
        assertThat(restored.state().steps()).hasSize(3);
        assertThat(query(root, "alice", 200).get(0)).isEqualTo(before);
        assertThat(REQUESTS.get()).isEqualTo(requests);
        var observation = query("/api/v1/agent-executions/usage?subjectId=" + report.id(), "alice", 200);
        assertThat(observation).hasSize(1);
        assertThat(observation.get(0).path("runId").asText()).isEqualTo(runId.toString());
        assertThat(observation.get(0).path("usageStatus").asText()).isEqualTo("REPORTED");
        assertThat(observation.get(0).path("totalTokens").asLong()).isEqualTo(12);
        assertThat(observation.get(0).path("queueMillis").asLong()).isGreaterThanOrEqualTo(0);
        send(report, "/" + runId + "/correct", "alice", correction(report.content()), UUID.randomUUID().toString(), 200);
        var corrected = query(root, "alice", 200).get(0);
        assertThat(corrected.path("financialVersion").asLong()).isEqualTo(2);
        assertThat(corrected.path("applicationVersion").asLong()).isEqualTo(2);
        assertThat(corrected.path("current").asBoolean()).isTrue();
        assertThat(corrected.path("status").asText()).isEqualTo("WAITING");
        assertThat(corrected.path("steps")).hasSize(6);
        assertThat(query("/api/v1/agent-executions/usage?subjectId=" + report.id(), "bob", 200)).isEmpty();
        assertThat(usage.list("foreign", "alice", report.id())).isEmpty();
        assertThat(handling.find("foreign", restored.context().id())).isEmpty();
    }

    @Test void handlingToolsRejectUnauthorizedIdentitiesStaleVersionsAndExtraCommands() throws Exception {
        var report = report(); String root = handlingPath(report);
        var start = Map.of("applicationVersion", 1, "financialVersion", 1, "goal", "整理资料");
        var task = command(root, "alice", start, UUID.randomUUID().toString(), 201);
        String inspect = root + "/" + task.path("id").asText() + "/inspect";
        for (String user : List.of("bob", "admin", "manager")) {
            query(root, user, 404);
            command(inspect, user, Map.of("expectedVersion", 1, "tool", "EXPENSE"), UUID.randomUUID().toString(), 404);
        }
        command(inspect, "alice", Map.of("expectedVersion", 1, "tool", "APPROVE"), UUID.randomUUID().toString(), 400);
        command(inspect, "alice", Map.of("expectedVersion", 1, "tool", "EXPENSE", "tenantId", "foreign"), UUID.randomUUID().toString(), 400);
        command(inspect, "alice", Map.of("expectedVersion", 1, "tool", "EXPENSE", "lineNo", 1), UUID.randomUUID().toString(), 422);
        command(inspect, "alice", Map.of("expectedVersion", 2, "tool", "EXPENSE"), UUID.randomUUID().toString(), 409);
        command(inspect, "alice", Map.of("expectedVersion", 1, "tool", "INVOICE", "referenceId", UUID.randomUUID()), UUID.randomUUID().toString(), 404);
        query(root + "?owner=alice", "alice", 400);
        query("/api/v1/agent-executions/usage?subjectId=" + report.id() + "&subjectId=" + report.id(), "alice", 400);
        var closed = command(root + "/" + task.path("id").asText() + "/close", "alice", Map.of("expectedVersion", 1), UUID.randomUUID().toString(), 200);
        assertThat(closed.path("status").asText()).isEqualTo("CLOSED");
        command(inspect, "alice", Map.of("expectedVersion", 2, "tool", "EXPENSE"), UUID.randomUUID().toString(), 409);
        assertThat(reports.find("demo", report.id()).orElseThrow().version()).isEqualTo(1);
    }

    @Test void failedCorrectionAlsoRollsBackHandlingStepsAndUnknownUsageStaysUnknown() throws Exception {
        var report = report(); String root = handlingPath(report);
        command(root, "alice", Map.of("applicationVersion", 1, "financialVersion", 1, "goal", "补齐材料"), UUID.randomUUID().toString(), 201);
        UUID runId = queue(report, checked(report)); worker.poll();
        var before = query(root, "alice", 200);
        var empty = new ExpenseContent(entity, report.content().type(), "缺少费用行", List.of(), List.of());
        send(report, "/" + runId + "/correct", "alice", correction(empty), UUID.randomUUID().toString(), 422);
        assertThat(query(root, "alice", 200)).isEqualTo(before);
        var second = report(); UUID pending = queue(second, checked(second));
        var interrupted = usage.begin("demo", "alice", AgentExecutionUsage.Kind.PRECHECK_EXPLANATION, pending, Instant.now());
        var persisted = usage.list("demo", "alice", second.id()).get(0);
        assertThat(persisted).isEqualTo(interrupted);
        assertThat(persisted.outcome()).isEqualTo("IN_PROGRESS");
        assertThat(persisted.totalTokens()).isNull();
        assertThat(persisted.completedAt()).isNull();
    }


    @Test void agentChoosesReadsConsumesRealResultAsksAndContinuesOriginalRun() throws Exception {
        var report = report(); String root = startAgent(report, List.of(), "agent-read"); int before = REQUESTS.get();
        agentWorker.poll();
        assertThat(PERSISTED_BEFORE_SEND.get()).isTrue();
        assertThat(query(root, "alice", 200).at("/state/status").asText()).isEqualTo("TOOL_READY");
        agentWorker.poll();
        var read = query(root, "alice", 200);
        assertThat(read.at("/state/steps/0/observation").asText()).contains("不可发送标题");
        agentWorker.poll();
        var question = query(root, "alice", 200);
        assertThat(question.at("/state/status").asText()).isEqualTo("NEEDS_INFORMATION");
        assertThat(LAST_BODY.get()).contains("不可发送标题");
        agentWorker.poll(); assertThat(REQUESTS.get()).isEqualTo(before + 2);
        command(root + "/resume", "alice", Map.of("expectedVersion", question.at("/state/version").asLong(), "answer", "办公用品用于本次客户培训", "acknowledgeUnknown", false), UUID.randomUUID().toString(), 200);
        agentWorker.poll();
        var completed = query(root, "alice", 200);
        assertThat(completed.at("/state/status").asText()).isEqualTo("COMPLETED");
        assertThat(completed.at("/state/steps")).hasSize(3);
        assertThat(completed.path("id")).isEqualTo(question.path("id"));
        assertThat(query("/api/v1/agent-executions/usage?subjectId=" + report.id(), "alice", 200)).hasSize(3);
        for (String user : List.of("bob", "admin")) query(root, user, 404);
        assertThat(completed.toString()).doesNotContain("DEMO_LOGIN", "loginReference", "token");
        assertThat(reports.find("demo", report.id()).orElseThrow().version()).isEqualTo(1);
    }

    @Test void explanationPreviewDeliveryAndLeaseFollowThePurposeTarget() throws Exception {
        try (var targets = new SeparateModelTargets(configuration, PrecheckExplanationRun.PROMPT_VERSION)) {
            var report = report(); var job = checked(report); int before = REQUESTS.get();
            var options = read(report, "/input?precheckId=" + job.input().id(), "alice", 200);
            assertThat(options.path("destination").asText()).isEqualTo(targets.purposeDestination());
            assertThat(options.path("providerId").asText()).isEqualTo(SeparateModelTargets.PURPOSE_PROVIDER);
            UUID id = queue(report, job); worker.poll(); var state = runs.find("demo", id).orElseThrow().state();
            assertThat(state.status()).isEqualTo(PrecheckExplanationRun.Status.COMPLETED);
            assertThat(state.leaseUntil()).isEqualTo(state.startedAt().plusSeconds(150));
            assertThat(REQUESTS.get()).isEqualTo(before + 1); assertThat(targets.globalRequests()).isZero();
        }
    }

    @Test void agentPreviewDeliveryAndLeaseFollowThePurposeTargetIncludingRepairAttempts() throws Exception {
        try (var targets = new SeparateModelTargets(configuration, ExpenseAgentRun.PROMPT_VERSION)) {
            var report = report(); String root = startAgent(report, List.of(), "agent-read"); int before = REQUESTS.get();
            var scope = Map.of("policyLineNos", List.of(), "invoiceIds", List.of(), "precheckIds", List.of(), "maxSteps", 8);
            var preview = command(root + "/preview", "alice", scope, UUID.randomUUID().toString(), 200);
            assertThat(preview.path("destination").asText()).isEqualTo(targets.purposeDestination());
            assertThat(preview.path("providerId").asText()).isEqualTo(SeparateModelTargets.PURPOSE_PROVIDER);
            var running = new AtomicReference<JsonNode>();
            DURING_AGENT.set(() -> {
                try { running.set(query(root, "alice", 200)); } catch (Exception failure) { throw new IllegalStateException(failure); }
            });
            agentWorker.poll();
            // 每次协议修复都是独立请求并各有完整超时预算，租约必须覆盖全部尝试及宽限。
            var state = running.get().path("state"); int attempts = 1 + configuration.getInvalidOutputRepairAttempts();
            assertThat(java.time.Duration.between(Instant.parse(state.path("updatedAt").asText()), Instant.parse(state.path("leaseUntil").asText())))
                    .isEqualTo(java.time.Duration.ofSeconds(SeparateModelTargets.PURPOSE_TIMEOUT_SECONDS * attempts + 30L));
            assertThat(query(root, "alice", 200).at("/state/status").asText()).isEqualTo("TOOL_READY");
            assertThat(REQUESTS.get()).isEqualTo(before + 1); assertThat(targets.globalRequests()).isZero();
        }
    }

    @Test void cancellingWhileModelIsInFlightRejectsItsLateDecision() throws Exception {
        var report = report(); String root = startAgent(report, List.of(), "agent-read");
        DURING_AGENT.set(() -> {
            try {
                var running = query(root, "alice", 200);
                command(root + "/cancel", "alice", Map.of("expectedVersion", running.at("/state/version").asLong()), UUID.randomUUID().toString(), 200);
            } catch (Exception failure) { throw new IllegalStateException(failure); }
        });
        agentWorker.poll(); var stopped = query(root, "alice", 200);
        assertThat(stopped.at("/state/status").asText()).isEqualTo("CANCELLED");
        assertThat(stopped.at("/state/steps/0/decision").isNull()).isTrue();
        int count = REQUESTS.get(); agentWorker.poll(); assertThat(REQUESTS.get()).isEqualTo(count);
        assertThat(query(root.replace("/agent", "/reads"), "alice", 200)).isEmpty();
    }

    @Test void changedExpenseOrDestinationStopsBeforeAnotherModelRequest() throws Exception {
        var report = report(); String root = startAgent(report, List.of(), "agent-read"); int before = REQUESTS.get();
        report.revise(1, report.content()); reports.update(report, 1, "alice", "FIXTURE_REVISE");
        agentWorker.poll(); assertThat(REQUESTS.get()).isEqualTo(before);
        assertThat(query(root, "alice", 200).at("/state/status").asText()).isEqualTo("FAILED");
        var next = report(); String second = startAgent(next, List.of(), "agent-read");
        configuration.setModel("changed-model"); agentWorker.poll();
        assertThat(REQUESTS.get()).isEqualTo(before); assertThat(query(second, "alice", 200).at("/state/status").asText()).isEqualTo("FAILED");
    }

    @Test void authorizationRejectsUnknownScopeAndInactiveEmployeeBeforeSending() throws Exception {
        var report = report(); String root = startAgent(report, List.of(), "agent-read");
        command(root + "/preview", "alice", Map.of("policyLineNos", List.of(), "invoiceIds", List.of(), "precheckIds", List.of(), "maxSteps", 8, "approve", true), UUID.randomUUID().toString(), 400);
        int before = REQUESTS.get();
        jdbc.update("UPDATE organization_person SET active=false WHERE tenant_id='demo' AND subject='alice'");
        try {
            agentWorker.poll(); assertThat(REQUESTS.get()).isEqualTo(before);
            assertThat(jdbc.queryForObject("SELECT status FROM agent_expense_orchestration WHERE report_id=?", String.class, report.id().toString())).isEqualTo("FAILED");
        } finally { jdbc.update("UPDATE organization_person SET active=true WHERE tenant_id='demo' AND subject='alice'"); }
    }

    @Test void preparedReadSurvivesRollbackAndRestoresWithoutAnotherExternalRequest() throws Exception {
        var report = report(); var task = command(handlingPath(report), "alice", Map.of("applicationVersion", 1, "financialVersion", 1, "goal", "读费用"), UUID.randomUUID().toString(), 201);
        var taskId = UUID.fromString(task.path("id").asText()); String key = UUID.randomUUID().toString();
        actors.set(alice);
        var input = new ExpenseHandlingController.Inspect(1L, ExpenseHandlingService.ReadTool.EXPENSE, null, null);
        var prepared = durableReads.prepare(report.id(), taskId, key, input);
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> { durableReads.record(report.id(), prepared); throw new IllegalStateException("Simulated receipt crash"); })).isInstanceOf(IllegalStateException.class);
        assertThat(durableReads.list(report.id(), taskId).get(0).status()).isEqualTo(HandlingReadExecution.Status.PREPARED);
        assertThat(handling.find("demo", taskId).orElseThrow().state().steps()).isEmpty();
        var recovered = durableReads.prepare(report.id(), taskId, key, input);
        assertThat(recovered.id()).isEqualTo(prepared.id());
        var receipt = tx.execute(status -> durableReads.record(report.id(), recovered));
        assertThat(receipt.task().steps()).hasSize(1);
        assertThat(durableReads.list(report.id(), taskId).get(0).status()).isEqualTo(HandlingReadExecution.Status.RECORDED);
        actors.clear();
    }

    @Test void failedPolicyReadCannotResumeAgainstAChangedDestination() throws Exception {
        var report = report(); var task = command(handlingPath(report), "alice", Map.of("applicationVersion", 1, "financialVersion", 1, "goal", "查制度"), UUID.randomUUID().toString(), 201);
        String root = handlingPath(report) + "/" + task.path("id").asText(); var calls = new AtomicInteger();
        org.mockito.Mockito.doAnswer(invocation -> { calls.incrementAndGet(); throw new io.agentflow.common.DomainException("FINANCE_GATEWAY_UNAVAILABLE", "Synthetic outage"); }).when(guidance).read(org.mockito.ArgumentMatchers.any());
        command(root + "/inspect", "alice", Map.of("expectedVersion", 1, "tool", "POLICY", "lineNo", 1), UUID.randomUUID().toString(), 503);
        var failed = query(root + "/reads", "alice", 200).get(0); String original = finance.getTenants().get("demo").getEndpoint();
        try {
            finance.getTenants().get("demo").setEndpoint(original + "/changed");
            command(root + "/reads/" + failed.path("id").asText() + "/resume", "alice", Map.of("expectedVersion", failed.path("version").asLong()), UUID.randomUUID().toString(), 409);
            assertThat(calls.get()).isEqualTo(1);
        } finally { finance.getTenants().get("demo").setEndpoint(original); }
    }

    @Test void revokedOriginalLoginCannotBeReplacedByAnotherLiveLogin() throws Exception {
        var report = report(); String task = command(handlingPath(report), "alice", Map.of("applicationVersion", 1, "financialVersion", 1, "goal", "核对材料"), UUID.randomUUID().toString(), 201).path("id").asText();
        String root = handlingPath(report) + "/" + task + "/agent"; var scope = Map.of("policyLineNos", List.of(), "invoiceIds", List.of(), "precheckIds", List.of(), "maxSteps", 8);
        var preview = command(root + "/preview", "alice", scope, UUID.randomUUID().toString(), 200); String bearer = token("alice");
        var response = mvc.perform(post(root).header("Authorization", bearer).header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType("application/json").content(json.write(Map.of("scope", scope, "targetDigest", preview.path("targetDigest").asText(), "consentDigest", preview.path("consentDigest").asText())))).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(202);
        auth.logout(bearer.substring(7)); int before = REQUESTS.get(); agentWorker.poll();
        assertThat(REQUESTS.get()).isEqualTo(before);
        assertThat(query(root, "alice", 200).at("/state/message").asText()).isEqualTo("UNAUTHENTICATED");
        assertThatThrownBy(actors::actor).isInstanceOf(io.agentflow.common.DomainException.class);
    }

    @Test void restartKeepsUnknownModelIdentityAndRequiresExplicitNewDecision() throws Exception {
        var report = report(); String root = startAgent(report, List.of(), "agent-read");
        UUID task = UUID.fromString(root.split("/")[6]);
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        UUID original = tx.execute(status -> {
            var run = agents.find("demo", task, true).orElseThrow().run(); var step = run.plan(Instant.now().minusSeconds(90), 1);
            agents.modelCall(run, "{}"); agents.save(run, 1); return step.id();
        });
        int before = REQUESTS.get(); agentWorker.poll();
        var interrupted = query(root, "alice", 200);
        assertThat(interrupted.at("/state/status").asText()).isEqualTo("INTERRUPTED"); assertThat(REQUESTS.get()).isEqualTo(before);
        command(root + "/resume", "alice", Map.of("expectedVersion", interrupted.at("/state/version").asLong(), "answer", "", "acknowledgeUnknown", false), UUID.randomUUID().toString(), 422);
        command(root + "/resume", "alice", Map.of("expectedVersion", interrupted.at("/state/version").asLong(), "answer", "确认继续", "acknowledgeUnknown", true), UUID.randomUUID().toString(), 200);
        agentWorker.poll(); var resumed = query(root, "alice", 200);
        assertThat(resumed.at("/state/steps/0/id").asText()).isEqualTo(original.toString());
        assertThat(resumed.at("/state/steps/1/id").asText()).isNotEqualTo(original.toString());
        assertThat(REQUESTS.get()).isEqualTo(before + 1);
    }

    @Test void policyReadIsPersistedBeforeExternalCallAndFailureResumesSameStep() throws Exception {
        var report = report(); var task = command(handlingPath(report), "alice", Map.of("applicationVersion", 1, "financialVersion", 1, "goal", "查制度"), UUID.randomUUID().toString(), 201);
        String root = handlingPath(report) + "/" + task.path("id").asText(); var calls = new AtomicInteger();
        UUID policy = UUID.randomUUID();
        org.mockito.Mockito.doAnswer(invocation -> {
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            var states = jdbc.queryForList("SELECT state_json FROM agent_handling_read WHERE handling_id=?", String.class, task.path("id").asText());
            assertThat(states).hasSize(1); assertThat(states.get(0)).contains("RUNNING", "authorizationDigest", "inputDigest");
            if (calls.incrementAndGet() == 1) throw new io.agentflow.common.DomainException("FINANCE_GATEWAY_UNAVAILABLE", "Synthetic interruption");
            return new ExpensePolicyGuidanceService.View(invocation.getArgument(0), new ExpensePolicyGuidance(policy, 1, "合成制度", "OFFICE", "办公费用", new ExpensePolicyDefinition.Constraints(ExpensePolicyDefinition.Effect.ALLOW, null, null, null, null, List.of(), false), "fixture", Instant.now().plusSeconds(120), null), null);
        }).when(guidance).read(org.mockito.ArgumentMatchers.any());
        command(root + "/inspect", "alice", Map.of("expectedVersion", 1, "tool", "POLICY", "lineNo", 1), UUID.randomUUID().toString(), 503);
        var failed = query(root + "/reads", "alice", 200).get(0);
        assertThat(failed.path("status").asText()).isEqualTo("FAILED");
        String recovery = root + "/reads/" + failed.path("id").asText() + "/resume"; String key = UUID.randomUUID().toString();
        var body = Map.of("expectedVersion", failed.path("version").asLong());
        var receipt = command(recovery, "alice", body, key, 200);
        assertThat(receipt.at("/task/steps")).hasSize(1); assertThat(receipt.at("/result/policy/guidance/policyId").asText()).isEqualTo(policy.toString());
        assertThat(command(recovery, "alice", body, key, 200)).isEqualTo(receipt);
        var restored = query(root + "/reads", "alice", 200); assertThat(restored).hasSize(1);
        assertThat(restored.get(0).path("id")).isEqualTo(failed.path("id")); assertThat(restored.get(0).path("status").asText()).isEqualTo("RECORDED");
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test void invoiceRunConfirmationIsBoundAndContinuesIntoDraftPreparation() throws Exception {
        byte[] bytes = "<EInvoice><Header><Version>0.31</Version></Header><TaxSupervisionInfo><InvoiceNumber>000077</InvoiceNumber></TaxSupervisionInfo></EInvoice>".getBytes(StandardCharsets.UTF_8);
        actors.set(alice); var original = invoiceWallet.reserve(new InvoiceWalletService.UploadInput("handling.xml", (long) bytes.length,
                java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)), InvoiceOriginal.Format.XML));
        invoiceWallet.upload(original.id(), new java.io.ByteArrayInputStream(bytes)); actors.clear();
        var report = report(); String root = startAgent(report, List.of(original.id()), "agent-invoice"); agentWorker.poll();
        var agent = query(root, "alice", 200); assertThat(agent.at("/state/status").asText()).isEqualTo("NEEDS_CONFIRMATION");
        String invoiceRoot = "/api/v1/invoices/" + original.id() + "/extraction-runs";
        var options = query(invoiceRoot + "/input", "alice", 200);
        var queued = command(invoiceRoot, "alice", Map.of("expectedOriginalId", options.at("/input/originalId").asText(), "expectedOriginalDigest", options.at("/input/originalDigest").asText(),
                "method", "STRUCTURED_XML", "externalSendConfirmed", false, "handling", Map.of("reportId", report.id(), "taskId", agent.path("taskId").asText())), UUID.randomUUID().toString(), 202);
        var binding = query(root, "alice", 200); assertThat(binding.at("/state/childId")).isEqualTo(queued.path("id"));
        extractionWorker.poll();
        var completed = query(invoiceRoot + "/" + queued.path("id").asText(), "alice", 200);
        command(invoiceRoot + "/" + queued.path("id").asText() + "/review", "alice", Map.of("expectedRunVersion", completed.path("version").asLong(), "action", "CONFIRM", "selected", List.of(Map.of("field", "INVOICE_NUMBER", "value", "000077"))), UUID.randomUUID().toString(), 200);
        agentWorker.poll(); var next = query(root, "alice", 200);
        assertThat(next.at("/state/status").asText()).isEqualTo("NEEDS_CONFIRMATION"); assertThat(next.at("/state/steps/1/decision/action").asText()).isEqualTo("DRAFT");
        assertThat(next.at("/state/steps/0/observation").asText()).contains("EMPLOYEE_CONFIRMED_INVOICE_FIELDS", "000077");
        var history = query(handlingPath(report), "alice", 200).get(0);
        assertThat(history.path("steps")).hasSize(1); assertThat(history.at("/steps/0/tool").asText()).isEqualTo("INVOICE_EXTRACTION");
        assertThat(history.at("/steps/0/outcome").asText()).isEqualTo("CONFIRMED");
        actors.set(alice); assertThat(invoiceWallet.get(original.id()).verification()).isEqualTo(Invoice.Verification.PENDING); actors.clear();
    }

    @Test void structuredCorrectionsApplyOnlySelectedServerSuggestionAndRecheckAtomically() throws Exception {
        var report = report(); var job = checked(report); MODE.set("patches");
        UUID id = remember(send(report, "", "alice", generation(job, List.of("precheck:result", ISSUE, "expense:field[1].DESCRIPTION", "expense:field[1].EXCEPTION_REASON")), UUID.randomUUID().toString(), 202)); worker.poll();
        var detail = read(report, "/" + id, "alice", 200); assertThat(detail.at("/suggestion/items/0/patches")).hasSize(2);
        var body = Map.of("expectedRunVersion", 3, "applicationVersion", 1, "financialVersion", 1, "selectedPatchIds", List.of("expense:field[1].DESCRIPTION"), "comment", "只采纳用途说明");
        String key = UUID.randomUUID().toString(); var receipt = send(report, "/" + id + "/correct/structured", "alice", body, key, 200);
        var saved = reports.find("demo", report.id()).orElseThrow();
        assertThat(saved.content().lines().get(0).description()).isEqualTo("本人核对后的费用用途");
        assertThat(saved.content().lines().get(0).exceptionReason()).isEqualTo(report.content().lines().get(0).exceptionReason());
        assertThat(saved.content().lines().get(0).claimedGross()).isEqualTo(report.content().lines().get(0).claimedGross());
        assertThat(saved.content().lines().get(0).allocations()).isEqualTo(report.content().lines().get(0).allocations());
        assertThat(jobs.find("demo", UUID.fromString(receipt.path("precheckId").asText())).orElseThrow().status()).isEqualTo(Status.QUEUED);
        assertThat(send(report, "/" + id + "/correct/structured", "alice", body, key, 200)).isEqualTo(receipt);
    }

    private String startAgent(ExpenseReport report, List<UUID> invoices, String mode) throws Exception {
        MODE.set(mode);
        String task = command(handlingPath(report), "alice", Map.of("applicationVersion", 1, "financialVersion", 1, "goal", "核对报销材料并补齐"), UUID.randomUUID().toString(), 201).path("id").asText();
        String root = handlingPath(report) + "/" + task + "/agent";
        var scope = Map.of("policyLineNos", List.of(), "invoiceIds", invoices, "precheckIds", List.of(), "maxSteps", 8);
        var preview = command(root + "/preview", "alice", scope, UUID.randomUUID().toString(), 200);
        var body = Map.of("scope", scope, "targetDigest", preview.path("targetDigest").asText(), "consentDigest", preview.path("consentDigest").asText());
        String key = UUID.randomUUID().toString(); var created = command(root, "alice", body, key, 202);
        assertThat(command(root, "alice", body, key, 202)).isEqualTo(created); return root;
    }

    private static String handlingPath(ExpenseReport report) { return "/api/v1/expense-reports/" + report.id() + "/handling-tasks"; }
    private JsonNode query(String path, String user, int expected) throws Exception {
        var response = mvc.perform(get(path).header("Authorization", token(user))).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(expected);
        return json.read(response.getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }
    private JsonNode command(String path, String user, Object body, String key, int expected) throws Exception {
        var response = mvc.perform(post(path).header("Authorization", token(user)).header("Idempotency-Key", key)
                .contentType("application/json").content(json.write(body))).andReturn().getResponse();
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(expected);
        return json.read(response.getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }

    @Test void confirmedCorrectionAtomicallySavesNewVersionsAndQueuesAuthoritativeRecheck() throws Exception {
        var report = report(); var job = checked(report); UUID id = queue(report, job); worker.poll();
        var content = new ExpenseContent(entity, report.content().type(), "本人确认的补正", report.content().lines(), List.of());
        var body = correction(content); String key = UUID.randomUUID().toString();
        var receipt = send(report, "/" + id + "/correct", "alice", body, key, 200);
        assertThat(receipt.path("runId").asText()).isEqualTo(id.toString());
        assertThat(receipt.at("/expense/applicationVersion").asLong()).isEqualTo(2);
        assertThat(receipt.at("/expense/financialVersion").asLong()).isEqualTo(2);
        assertThat(receipt.at("/expense/applicationStatus").asText()).isEqualTo("DRAFT");
        assertThat(receipt.at("/expense/content/title").asText()).isEqualTo(content.title());
        UUID nextId = UUID.fromString(receipt.path("precheckId").asText());
        var next = jobs.find("demo", nextId).orElseThrow();
        assertThat(next.status()).isEqualTo(Status.QUEUED);
        assertThat(next.input().applicationVersion()).isEqualTo(2);
        assertThat(next.input().financialVersion()).isEqualTo(2);
        assertThat(next.input().initiator()).isEqualTo(job.input().initiator());
        assertThat(next.input().accountingDate()).isEqualTo(job.input().accountingDate());
        assertThat(next.input().targetDigest()).isEqualTo(job.input().targetDigest());
        assertThat(jobs.find("demo", job.input().id())).contains(job);
        var history = read(report, "/" + id, "alice", 200);
        assertThat(history.path("status").asText()).isEqualTo("ADOPTED");
        assertThat(history.at("/correction/precheckId").asText()).isEqualTo(nextId.toString());
        assertThat(history.at("/correction/appliedBy").asText()).isEqualTo("alice");
        assertThat(send(report, "/" + id + "/correct", "alice", body, key, 200)).isEqualTo(receipt);
        send(report, "/" + id + "/correct", "alice", body, UUID.randomUUID().toString(), 409);
        assertThat(reports.find("demo", report.id()).orElseThrow().version()).isEqualTo(2);
        assertThat(jobs.latestAttempt("demo", report.id())).isEqualTo(2);
        assertThat(transitions(id)).isEqualTo(4);
        assertThat(corrections.find("foreign", id)).isEmpty();
        for (String user : List.of("bob", "admin", "manager")) send(report, "/" + id + "/correct", user, body, key, 404);
    }

    @Test void recheckFailureRollsBackAdoptionFinancialRevisionAndReceipt() throws Exception {
        var report = report(); var original = report.state(); UUID id = queue(report, checked(report)); worker.poll();
        // 空费用草稿可以保存，但不能预检，用来验证最后一步拒绝时前两步也回滚。
        var empty = new ExpenseContent(entity, report.content().type(), "缺少费用行", List.of(), List.of());
        send(report, "/" + id + "/correct", "alice", correction(empty), UUID.randomUUID().toString(), 422);
        assertThat(reports.find("demo", report.id()).orElseThrow().state()).isEqualTo(original);
        assertThat(applications.findById("demo", report.applicationId()).orElseThrow().version()).isEqualTo(1);
        assertThat(runs.find("demo", id).orElseThrow().state().status()).isEqualTo(PrecheckExplanationRun.Status.COMPLETED);
        assertThat(transitions(id)).isEqualTo(3);
        assertThat(jobs.latestAttempt("demo", report.id())).isEqualTo(1);
        assertThat(corrections.find("demo", id)).isEmpty();
        // 回滚后的解释仍可由本人修正后重新确认。
        send(report, "/" + id + "/correct", "alice", correction(report.content()), UUID.randomUUID().toString(), 200);
    }

    @Test void correctionRejectsStaleVersionsAndCannotSmuggleApprovalCommands() throws Exception {
        var report = report(); UUID id = queue(report, checked(report)); worker.poll();
        var body = (ObjectNode) json.read(json.write(correction(report.content())), JsonNode.class);
        body.put("applicationVersion", 2);
        send(report, "/" + id + "/correct", "alice", body, UUID.randomUUID().toString(), 409);
        body.put("applicationVersion", 1).put("approve", true);
        send(report, "/" + id + "/correct", "alice", body, UUID.randomUUID().toString(), 400);
        body.remove("approve"); body.putArray("selectedIssueIds").add(ISSUE).add(ISSUE);
        send(report, "/" + id + "/correct", "alice", body, UUID.randomUUID().toString(), 422);
        checked(report);
        send(report, "/" + id + "/correct", "alice", correction(report.content()), UUID.randomUUID().toString(), 409);
        assertThat(reports.find("demo", report.id()).orElseThrow().version()).isEqualTo(1);
        assertThat(transitions(id)).isEqualTo(3);
        assertThat(corrections.find("demo", id)).isEmpty();
    }

    private Map<String, Object> correction(ExpenseContent content) {
        return Map.of("expectedRunVersion", 3, "applicationVersion", 1, "financialVersion", 1,
                "selectedIssueIds", List.of(ISSUE), "comment", "本人已核对补正", "content", content);
    }

    @DynamicPropertySource static void properties(DynamicPropertyRegistry properties) {
        properties.add("agentflow.assist.endpoint", () -> ENDPOINT);
        properties.add("agentflow.finance-gateway.tenants.demo.endpoint", () -> "http://127.0.0.1:" + MODEL.getAddress().getPort() + "/finance");
        properties.add("agentflow.finance-gateway.tenants.demo.allow-unauthenticated-loopback", () -> true);
        properties.add("agentflow.attachments.directory", () -> System.getProperty("java.io.tmpdir") + "/agentflow-precheck-explanation-fixtures");
    }
    @BeforeEach void setup() {
        wire = json; modelDatabase = jdbc; MODE.set("success"); DURING_AGENT.set(null); PERSISTED_BEFORE_SEND.set(false); configuration.setEnabled(true); configuration.setEndpoint(ENDPOINT);
        configuration.setModel("synthetic-explanation"); configuration.setTimeoutSeconds(2);
        var admin = new Actor("demo", "admin", Set.of("ADMIN"));
        if (jdbc.queryForObject("SELECT COUNT(*) FROM organization_directory WHERE tenant_id='demo'", Integer.class) == 0) organization.initialize(admin);
        entity = organization.createUnit(admin, OrganizationUnit.Kind.LEGAL_ENTITY, "解释合成法人", null, null, true).id();
        var department = organization.createUnit(admin, OrganizationUnit.Kind.DEPARTMENT, "解释合成部门", entity, null, true);
        var position = organization.createUnit(admin, OrganizationUnit.Kind.POSITION, "解释合成岗位", entity, null, true);
        var found = jdbc.queryForList("SELECT id FROM organization_person WHERE tenant_id='demo' AND subject='alice'", String.class);
        UUID person = found.isEmpty() ? organization.createPerson(admin, "alice", "合成员工", true, false).id() : UUID.fromString(found.get(0));
        appointment = organization.createAppointment(admin, person, department.id(), position.id(), true);
    }
    @AfterEach void settle() {
        org.mockito.Mockito.reset(guidance);
        jdbc.update("UPDATE agent_expense_orchestration SET status='CANCELLED' WHERE status NOT IN ('COMPLETED','FAILED','CANCELLED','LIMIT_REACHED')");
        actors.clear(); configuration.setEnabled(true); configuration.setEndpoint(ENDPOINT); configuration.setModel("synthetic-explanation"); configuration.setTimeoutSeconds(2);
        for (UUID id : queued) {
            service.claim("demo", id, Instant.now()); service.finish("demo", id, null, AssistRun.Failure.MODEL_UNAVAILABLE, Instant.now());
        }
    }
    /** 关闭本类的回环服务，最后放下静态引用：它经测试实例或回调指向上下文 Bean，否则被缓存淘汰的 Spring 上下文无法回收；须在同一方法末尾执行，多个 @AfterAll 之间没有确定顺序。 */
    @AfterAll static void stop() { MODEL.stop(0); HTTP_THREADS.shutdownNow(); DURING_AGENT.set(null); wire = null; modelDatabase = null; }

    @Test
    void tracePersistsThroughQueueAndReachesModel() throws Exception {
        var report = report();
        UUID id = queue(report, checked(report));
        String expectedTrace = lastRequestTrace;
        assertThat(DiagnosticContext.validTrace(expectedTrace)).isTrue();
        assertThat(MDC.get(DiagnosticContext.TRACE_ID)).isNull();
        assertThat(jdbc.queryForMap("SELECT * FROM agent_precheck_explanation_run WHERE tenant_id='demo' AND id=?", id.toString())
                .get("TRACE_ID")).isEqualTo(expectedTrace);
        LAST_TRACE.set(null);
        worker.poll();
        assertThat(LAST_TRACE.get()).isEqualTo(expectedTrace);
        assertThat(jdbc.queryForMap("SELECT * FROM agent_precheck_explanation_run WHERE tenant_id='demo' AND id=?", id.toString())
                .get("TRACE_ID")).isEqualTo(expectedTrace);
        assertThat(MDC.get(DiagnosticContext.TRACE_ID)).isNull();
        assertThat(MDC.get(DiagnosticContext.TENANT_ID)).isNull();
    }

    @Test void explicitInputAndIdempotentReviewNeverChangeFinancialFactsOrRuleResult() throws Exception {
        var report = report(); var job = checked(report); var original = reports.find("demo", report.id()).orElseThrow().state();
        var application = applications.findById("demo", report.applicationId()).orElseThrow(); int before = REQUESTS.get();
        var options = read(report, "/input?precheckId=" + job.input().id(), "alice", 200);
        assertThat(options.path("enabled").asBoolean()).isTrue();
        assertThat(java.util.stream.StreamSupport.stream(options.path("sources").spliterator(), false).filter(value -> !value.at("/reference/sourceId").asText().startsWith("expense:field[")).toList().toString()).contains(ISSUE, "expense:line[1]", "BUDGET_INSUFFICIENT")
                .doesNotContain("不可发送说明", "不可发送例外", "不可发送归属", "不可发送标题", "employeeId", "dependencyDigest", "invoiceIds");
        var body = generation(job, List.of("precheck:result", ISSUE)); String key = UUID.randomUUID().toString();
        var receipt = send(report, "", "alice", body, key, 202); UUID id = remember(receipt);
        assertThat(send(report, "", "alice", body, key, 202)).isEqualTo(receipt);
        send(report, "", "alice", body, UUID.randomUUID().toString(), 409);
        assertThat(receipt.toString()).doesNotContain("sources", "suggestion", "content");
        assertThat(REQUESTS.get()).isEqualTo(before); worker.poll();
        var detail = read(report, "/" + id, "alice", 200);
        assertThat(detail.path("status").asText()).isEqualTo("COMPLETED"); assertThat(detail.path("canAdopt").asBoolean()).isTrue();
        assertThat(detail.path("result").asText()).isEqualTo("BLOCKED");
        assertThat(LAST_BODY.get()).contains(ISSUE, "BUDGET_INSUFFICIENT").doesNotContain("expense:line[1]", report.id().toString(), report.applicationId().toString(),
                job.input().id().toString(), "alice", "tenantId", "不可发送", "dependencyDigest", "targetDigest");
        var review = Map.of("expectedRunVersion", 3, "action", "ADOPT", "selectedIssueIds", List.of(ISSUE), "comment", "已核对原检查");
        String reviewKey = UUID.randomUUID().toString(); var adopted = send(report, "/" + id + "/review", "alice", review, reviewKey, 200);
        assertThat(send(report, "/" + id + "/review", "alice", review, reviewKey, 200)).isEqualTo(adopted);
        assertThat(adopted.path("status").asText()).isEqualTo("ADOPTED");
        assertThat(reports.find("demo", report.id()).orElseThrow().state()).isEqualTo(original);
        assertThat(applications.findById("demo", report.applicationId()).orElseThrow().version()).isEqualTo(application.version());
        assertThat(jobs.find("demo", job.input().id())).contains(job);
        assertThat(transitions(id)).isEqualTo(4);
        assertThat(read(report, "/" + id, "alice", 200).path("suggestion")).isEqualTo(detail.path("suggestion"));
    }

    @Test void readsWritesAndReplaysRemainOwnerOnlyAndQueriesAreStrict() throws Exception {
        var report = report(); var job = checked(report); var body = generation(job, List.of("precheck:result", ISSUE));
        String key = UUID.randomUUID().toString(); UUID id = remember(send(report, "", "alice", body, key, 202));
        for (String user : List.of("admin", "bob", "manager")) {
            read(report, "", user, 404); read(report, "/input?precheckId=" + job.input().id(), user, 404); read(report, "/" + id, user, 404);
            send(report, "", user, body, key, 404); send(report, "/" + id + "/review", user, Map.of("expectedRunVersion", 3, "action", "DISMISS"), key, 404);
        }
        read(report(), "/" + id, "alice", 404);
        String foreign = UUID.randomUUID().toString();
        org.mockito.Mockito.doReturn(new Actor("foreign", "alice", Set.of("EMPLOYEE"))).when(auth).authenticate(foreign);
        assertThat(mvc.perform(get(path(report)).header("Authorization", "Bearer " + foreign)).andReturn().getResponse().getStatus()).isEqualTo(404);
        for (String query : List.of("?page=-1", "?page=01", "?page=0&page=1", "?pageSize=51", "?tenantId=demo")) read(report, query, "alice", 400);
        for (String query : List.of("", "?precheckId=1-1-1-1-1", "?precheckId=" + job.input().id() + "&precheckId=" + job.input().id(), "?precheckId=" + job.input().id() + "&userId=alice")) {
            read(report, "/input" + query, "alice", 400);
        }
        read(report, "/" + id + "?expand=true", "alice", 400);
        var page = read(report, "?page=0&pageSize=1", "alice", 200);
        assertThat(page.path("total").asLong()).isEqualTo(1); assertThat(page.path("items").toString()).doesNotContain("sources", "suggestion", "content");
    }

    @Test void queueRejectsUnselectedPrivateSourcesUnknownFieldsAndWrongPrecheckVersion() throws Exception {
        var report = report(); var job = checked(report);
        for (var selection : List.of(List.of("precheck:result"), List.of(ISSUE), List.of("precheck:result", ISSUE, ISSUE))) {
            send(report, "", "alice", generation(job, selection), UUID.randomUUID().toString(), 422);
        }
        send(report, "", "alice", generation(job, List.of("precheck:result", ISSUE, "application:title")), UUID.randomUUID().toString(), 403);
        var body = (ObjectNode) json.read(json.write(generation(job, List.of("precheck:result", ISSUE))), JsonNode.class);
        body.put("applicationVersion", 2); send(report, "", "alice", body, UUID.randomUUID().toString(), 409);
        body.put("applicationVersion", 1).put("targetDigest", "0".repeat(64)); send(report, "", "alice", body, UUID.randomUUID().toString(), 409);
        body.put("targetDigest", configuration.targetDigest(PrecheckExplanationRun.PROMPT_VERSION)).put("approved", true);
        send(report, "", "alice", body, UUID.randomUUID().toString(), 400);
        var other = checked(report()); body.remove("approved"); body.put("precheckId", other.input().id().toString());
        send(report, "", "alice", body, UUID.randomUUID().toString(), 404);
    }

    @Test void supersededCheckPreventsAdoptionButAllowsDismissalAndNewGeneration() throws Exception {
        var report = report(); var job = checked(report); UUID id = queue(report, job); worker.poll(); var old = read(report, "/" + id, "alice", 200);
        var newer = checked(report);
        assertThat(read(report, "/" + id, "alice", 200).path("unavailableCode").asText()).isEqualTo("PRECHECK_SUPERSEDED");
        send(report, "/" + id + "/review", "alice", Map.of("expectedRunVersion", 3, "action", "ADOPT", "selectedIssueIds", List.of(ISSUE)), UUID.randomUUID().toString(), 409);
        assertThat(transitions(id)).isEqualTo(3);
        send(report, "/" + id + "/review", "alice", Map.of("expectedRunVersion", 3, "action", "DISMISS"), UUID.randomUUID().toString(), 200);
        assertThat(read(report, "/" + id, "alice", 200).path("suggestion")).isEqualTo(old.path("suggestion"));
        UUID next = queue(report, newer); worker.poll(); assertThat(runs.find("demo", next).orElseThrow().state().status()).isEqualTo(PrecheckExplanationRun.Status.COMPLETED);
    }

    @Test void queueAndPresendRecheckFreshnessWithoutIssuingModelHttp() throws Exception {
        var report = report(); UUID id = queue(report, checked(report)); int before = REQUESTS.get(); checked(report); worker.poll();
        assertThat(runs.find("demo", id).orElseThrow().state().failure()).isEqualTo(AssistRun.Failure.INPUT_UNAVAILABLE);
        var current = checked(report); UUID next = queue(report, current); var context = service.claim("demo", next, Instant.now());
        assertThat(context).isNotNull(); checked(report);
        assertThat(service.sendable(context, Instant.now())).isFalse();
        assertThat(runs.find("demo", next).orElseThrow().state().failure()).isEqualTo(AssistRun.Failure.INPUT_UNAVAILABLE);
        assertThat(REQUESTS.get()).isEqualTo(before);
    }

    @Test void changedTargetDisabledConfigurationAndExpiredFactsFailWithoutSending() throws Exception {
        var report = report(); var job = checked(report); UUID id = queue(report, job); int before = REQUESTS.get();
        configuration.setModel("changed-target"); worker.poll(); assertThat(runs.find("demo", id).orElseThrow().state().failure()).isEqualTo(AssistRun.Failure.MODEL_UNAVAILABLE);
        configuration.setModel("synthetic-explanation"); UUID next = queue(report, job); var context = service.claim("demo", next, Instant.now());
        configuration.setEnabled(false); assertThat(service.sendable(context, Instant.now())).isFalse();
        assertThat(read(report, "/input?precheckId=" + job.input().id(), "alice", 200).path("enabled").asBoolean()).isFalse();
        configuration.setEnabled(true); UUID expired = queue(report, job);
        assertThat(service.claim("demo", expired, job.result().observation().validUntil())).isNull();
        assertThat(runs.find("demo", expired).orElseThrow().state().failure()).isEqualTo(AssistRun.Failure.INPUT_UNAVAILABLE);
        assertThat(REQUESTS.get()).isEqualTo(before);
    }

    @Test void concurrentClaimHasOneWinnerAndExpiredLeaseNeverReissuesOrAcceptsLateResult() throws Exception {
        var report = report(); UUID id = queue(report, checked(report)); var start = new CountDownLatch(1); var pool = Executors.newFixedThreadPool(2);
        try {
            var one = pool.submit(() -> { start.await(); return service.claim("demo", id, Instant.now()); });
            var two = pool.submit(() -> { start.await(); return service.claim("demo", id, Instant.now()); }); start.countDown();
            assertThat(java.util.stream.Stream.of(one.get(10, TimeUnit.SECONDS), two.get(10, TimeUnit.SECONDS)).filter(java.util.Objects::nonNull).count()).isEqualTo(1);
        } finally { pool.shutdownNow(); }
        var running = runs.find("demo", id).orElseThrow(); int before = REQUESTS.get();
        assertThat(service.claim("demo", id, running.state().leaseUntil())).isNull();
        service.finish("demo", id, null, AssistRun.Failure.MODEL_UNAVAILABLE, running.state().leaseUntil().plusSeconds(1)); worker.poll();
        assertThat(runs.find("demo", id).orElseThrow().state().failure()).isEqualTo(AssistRun.Failure.MODEL_TIMEOUT);
        assertThat(transitions(id)).isEqualTo(3); assertThat(REQUESTS.get()).isEqualTo(before);
    }

    @Test void reviewAndTransitionAppendRollBackTogether() throws Exception {
        var report = report(); UUID id = queue(report, checked(report)); worker.poll();
        jdbc.execute("ALTER TABLE agent_precheck_explanation_transition ADD CONSTRAINT fixture_no_adoption CHECK(run_id<>'" + id + "' OR status<>'ADOPTED')");
        actors.set(alice);
        try {
            assertThatThrownBy(() -> service.review(report.id(), id, 3, AssistExecutionService.ReviewAction.ADOPT, List.of(ISSUE), "失败后一起回滚"))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertThat(runs.find("demo", id).orElseThrow().state().status()).isEqualTo(PrecheckExplanationRun.Status.COMPLETED);
            assertThat(transitions(id)).isEqualTo(3);
        } finally { actors.clear(); jdbc.execute("ALTER TABLE agent_precheck_explanation_transition DROP CONSTRAINT fixture_no_adoption"); }
    }

    @ParameterizedTest @ValueSource(strings = {"extra", "number", "forged", "omitted", "duplicate", "no-correction", "extra-reference", "tool", "truncated"})
    void malformedModelOutputCannotBecomeReviewable(String mode) throws Exception {
        var report = report(); UUID id = queue(report, checked(report)); MODE.set(mode); worker.poll();
        var value = runs.find("demo", id).orElseThrow(); assertThat(value.state().status()).isEqualTo(PrecheckExplanationRun.Status.FAILED);
        assertThat(value.state().failure()).isEqualTo(AssistRun.Failure.INVALID_MODEL_OUTPUT); assertThat(value.state().suggestion()).isNull();
        assertThat(reports.find("demo", report.id()).orElseThrow().version()).isEqualTo(1);
        var observed = usage.list("demo", "alice", report.id()).get(0);
        assertThat(observed.outcome()).isEqualTo("INVALID_MODEL_OUTPUT");
        assertThat(observed.totalTokens()).isEqualTo(12L);
    }

    @Test void transportErrorsBecomeStableFailuresAndDoNotAutomaticallyRetry() throws Exception {
        var report = report(); UUID id = queue(report, checked(report)); MODE.set("http-error"); int before = REQUESTS.get(); worker.poll(); worker.poll();
        assertThat(runs.find("demo", id).orElseThrow().state().failure()).isEqualTo(AssistRun.Failure.MODEL_UNAVAILABLE);
        assertThat(REQUESTS.get()).isEqualTo(before + 1);
    }

    @Test void optedInExpenseLineContainsOnlyItsWhitelistedClaimedFacts() throws Exception {
        var report = report(); var job = checked(report);
        UUID id = remember(send(report, "", "alice", generation(job, List.of("precheck:result", ISSUE, "expense:line[1]")), UUID.randomUUID().toString(), 202));
        worker.poll(); var sent = json.read(LAST_BODY.get(), JsonNode.class);
        var input = json.read(sent.at("/messages/1/content").asText(), JsonNode.class);
        var source = java.util.stream.StreamSupport.stream(input.path("sources").spliterator(), false)
                .filter(value -> value.at("/reference/sourceId").asText().equals("expense:line[1]")).findFirst().orElseThrow();
        var line = json.read(source.path("content").asText(), JsonNode.class);
        assertThat(line.path("categoryCode").asText()).isEqualTo("OFFICE");
        assertThat(new BigDecimal(line.at("/claimedGross/value").asText())).isEqualByComparingTo("100.00");
        assertThat(line.path("invoiceCount").asInt()).isZero();
        assertThat(source.toString()).doesNotContain("不可发送", "allocations", "invoiceIds", "legalEntityId", "employeeId");
        assertThat(runs.find("demo", id).orElseThrow().state().status()).isEqualTo(PrecheckExplanationRun.Status.COMPLETED);
    }

    @Test void financialRevisionInvalidatesReviewAndReviewCannotAcceptExtraActions() throws Exception {
        var report = report(); var job = checked(report); UUID id = queue(report, job); worker.poll();
        send(report, "/" + id + "/review", "alice", Map.of("expectedRunVersion", 3, "action", "ADOPT", "selectedIssueIds", List.of("precheck:finding[1]")), UUID.randomUUID().toString(), 422);
        send(report, "/" + id + "/review", "alice", Map.of("expectedRunVersion", 3, "action", "ADOPT", "selectedIssueIds", List.of(ISSUE), "amount", "0"), UUID.randomUUID().toString(), 400);
        report.revise(1, report.content()); reports.update(report, 1, "alice", "FIXTURE_REVISE");
        assertThat(read(report, "/" + id, "alice", 200).path("canAdopt").asBoolean()).isFalse();
        send(report, "/" + id + "/review", "alice", Map.of("expectedRunVersion", 3, "action", "ADOPT", "selectedIssueIds", List.of(ISSUE)), UUID.randomUUID().toString(), 409);
        assertThat(transitions(id)).isEqualTo(3); assertThat(reports.find("demo", report.id()).orElseThrow().version()).isEqualTo(2);
    }

    @Test void legacyCheckWithoutObservationIsReadableButCannotBeAuthorizedForExplanation() throws Exception {
        var report = report(); var job = checked(report); var state = (ObjectNode) json.read(json.write(job), JsonNode.class);
        ((ObjectNode) state.path("result")).remove("observation"); String legacy = json.write(state);
        jdbc.update("UPDATE expense_precheck_job SET state_json=? WHERE tenant_id='demo' AND id=?", legacy, job.input().id().toString());
        var input = read(report, "/input?precheckId=" + job.input().id(), "alice", 200);
        assertThat(input.path("unavailableCode").asText()).isEqualTo("PRECHECK_EXPLANATION_REFRESH_REQUIRED");
        assertThat(input.path("sources")).isEmpty();
        send(report, "", "alice", generation(job, List.of("precheck:result", ISSUE)), UUID.randomUUID().toString(), 409);
        assertThat(jdbc.queryForObject("SELECT state_json FROM expense_precheck_job WHERE tenant_id='demo' AND id=?", String.class, job.input().id().toString())).isEqualTo(legacy);
    }

    @Test void disabledOriginalAppointmentStopsSendingAfterClaim() throws Exception {
        var report = report(); UUID id = queue(report, checked(report)); var context = service.claim("demo", id, Instant.now()); int before = REQUESTS.get();
        jdbc.update("UPDATE organization_appointment SET active=FALSE WHERE tenant_id='demo' AND id=?", appointment.id().toString());
        assertThat(service.sendable(context, Instant.now())).isFalse(); worker.poll();
        assertThat(runs.find("demo", id).orElseThrow().state().failure()).isEqualTo(AssistRun.Failure.INPUT_UNAVAILABLE);
        assertThat(REQUESTS.get()).isEqualTo(before);
    }

    private ExpenseReport report() {
        var amount = new Money(new BigDecimal("100"), "CNY");
        var line = new ExpenseLine(1, "OFFICE", LocalDate.now(), null, "SH", BigDecimal.ONE, ExpenseLine.Unit.ITEM, amount, Money.zero("CNY"), List.of(), null,
                List.of(new CostAllocation("不可发送归属", null, amount)), "不可发送说明", "不可发送例外");
        var content = new ExpenseContent(entity, ExpenseContent.Type.DAILY, "不可发送标题", List.of(line), List.of()); UUID id = UUID.randomUUID();
        var app = Application.draftBusiness(UUID.randomUUID(), "demo", "SYNTHETIC-" + UUID.randomUUID(), "fixture", 1, "alice", content.title(), Map.of(), null, null, null,
                new BusinessReference(BusinessReference.Type.EXPENSE, id));
        applications.save(app); var report = ExpenseReport.draft(id, "demo", app.id(), "alice", content); reports.create(report, "alice"); return report;
    }
    private ExpensePrecheckJob checked(ExpenseReport report) {
        actors.set(alice); UUID id;
        try { id = prechecks.queue(report.id(), new ExpensePrecheckService.QueueInput(1L, 1L, appointment.id(), LocalDate.now(), finance.destination("demo").orElseThrow().digest("demo"))).id(); }
        finally { actors.clear(); }
        var running = prechecks.claim("demo", id, Instant.now());
        var observation = observations.capture(report, Instant.now().truncatedTo(ChronoUnit.MILLIS)).observation();
        prechecks.finish(running, new Result(null, List.of(new Finding(Stage.BUDGET, 1, Nature.REJECTED, "BUDGET_INSUFFICIENT")), observation), Instant.now());
        var job = jobs.find("demo", id).orElseThrow(); assertThat(job.status()).isEqualTo(Status.BLOCKED); return job;
    }
    private Map<String, Object> generation(ExpensePrecheckJob job, List<String> sources) {
        return Map.of("precheckId", job.input().id(), "applicationVersion", 1, "financialVersion", 1,
                "targetDigest", configuration.targetDigest(PrecheckExplanationRun.PROMPT_VERSION), "sourceIds", sources);
    }
    private UUID queue(ExpenseReport report, ExpensePrecheckJob job) throws Exception {
        return remember(send(report, "", "alice", generation(job, List.of("precheck:result", ISSUE)), UUID.randomUUID().toString(), 202));
    }
    private UUID remember(JsonNode receipt) { UUID id = UUID.fromString(receipt.path("id").asText()); queued.add(id); return id; }
    private JsonNode read(ExpenseReport report, String suffix, String user, int expected) throws Exception {
        var response = mvc.perform(get(path(report) + suffix).header("Authorization", token(user))).andReturn().getResponse();
        lastRequestTrace = response.getHeader(DiagnosticContext.HEADER);
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(expected);
        if (expected == 200) assertThat(response.getHeader("Cache-Control")).contains("no-store");
        return json.read(response.getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }
    private JsonNode send(ExpenseReport report, String suffix, String user, Object body, String key, int expected) throws Exception {
        var response = mvc.perform(post(path(report) + suffix).header("Authorization", token(user)).header("Idempotency-Key", key)
                .contentType("application/json").content(json.write(body))).andReturn().getResponse();
        lastRequestTrace = response.getHeader(DiagnosticContext.HEADER);
        assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(expected);
        return json.read(response.getContentAsString(StandardCharsets.UTF_8), JsonNode.class);
    }
    private String token(String user) { return "Bearer " + auth.login("demo", user, "demo").token(); }
    private static String path(ExpenseReport report) { return "/api/v1/expense-reports/" + report.id() + "/precheck-explanations"; }
    private long transitions(UUID id) { return jdbc.queryForObject("SELECT COUNT(*) FROM agent_precheck_explanation_transition WHERE tenant_id='demo' AND run_id=?", Long.class, id.toString()); }
    private static HttpServer server() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0); server.setExecutor(HTTP_THREADS);
            server.createContext("/v1/chat/completions", exchange -> {
                REQUESTS.incrementAndGet(); String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8); LAST_BODY.set(body); LAST_TRACE.set(exchange.getRequestHeaders().getFirst(DiagnosticContext.HEADER));
                var request = wire.read(body, JsonNode.class); var input = wire.read(request.at("/messages/1/content").asText(), JsonNode.class);
                if (input.has("goal")) {
                    var during = DURING_AGENT.getAndSet(null); if (during != null) during.run();
                    PERSISTED_BEFORE_SEND.set(modelDatabase.queryForObject("SELECT COUNT(*) FROM agent_handling_model_call WHERE input_json=?", Integer.class, request.at("/messages/1/content").asText()) > 0);
                    String action = MODE.get().equals("agent-invoice") ? "EXTRACT_INVOICE" : !input.path("answers").isEmpty() ? "FINISH" : input.path("history").isEmpty() ? "EXPENSE" : "ASK_USER";
                    var decision = wire.read("{}", ObjectNode.class); decision.put("action", action).putNull("referenceId").putNull("lineNo").put("message", action.equals("ASK_USER") ? "请说明费用用途" : "按本次目标继续");
                    if (action.equals("EXTRACT_INVOICE")) decision.put("referenceId", input.at("/scope/invoiceIds/0").asText());
                    byte[] response = wire.write(Map.of("model", "synthetic-agent", "usage", Map.of("prompt_tokens", 8, "completion_tokens", 4, "total_tokens", 12), "choices", List.of(Map.of("finish_reason", "stop", "message", Map.of("role", "assistant", "content", wire.write(decision)))))).getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(200, response.length);
                    try { exchange.getResponseBody().write(response); } finally { exchange.close(); } return;
                }
                var source = java.util.stream.StreamSupport.stream(input.path("sources").spliterator(), false)
                        .filter(value -> value.at("/reference/sourceId").asText().equals(ISSUE)).findFirst().orElseThrow();
                var item = wire.read(wire.write(Map.of("issueSourceId", ISSUE, "explanation", "原检查显示预算不足，请核对费用归属后重新预检。",
                        "corrections", List.of("核对预算口径与可用额度"), "evidence", List.of(source.path("reference")))), ObjectNode.class);
                var output = wire.read(wire.write(Map.of("items", List.of(item))), ObjectNode.class); String mode = MODE.get();
                if (mode.equals("patches")) {
                    var patches = item.putArray("patches"); var references = item.withArray("evidence");
                    for (var fieldSource : input.path("sources")) {
                        String sourceId = fieldSource.at("/reference/sourceId").asText();
                        if (sourceId.startsWith("expense:field[")) {
                            references.add(fieldSource.path("reference"));
                            patches.addObject().put("lineNo", 1).put("field", sourceId.contains("DESCRIPTION") ? "DESCRIPTION" : "EXCEPTION_REASON")
                                    .put("beforeValue", fieldSource.path("content").asText()).put("afterValue", "本人核对后的费用用途").put("impact", "补充用途后仍需重新预检");
                        }
                    }
                }
                switch (mode) {
                    case "extra" -> item.put("approved", true);
                    case "number" -> item.put("explanation", 1);
                    case "forged" -> ((ObjectNode) item.at("/evidence/0")).put("contentDigest", "0".repeat(64));
                    case "omitted" -> output.putArray("items");
                    case "duplicate" -> output.putArray("items").add(item).add(item);
                    case "no-correction" -> item.putArray("corrections");
                    case "extra-reference" -> ((ObjectNode) item.at("/evidence/0")).put("trusted", true);
                    default -> { }
                }
                if (!Set.of("omitted", "duplicate").contains(mode)) output.putArray("items").add(item);
                var message = wire.read(wire.write(Map.of("role", "assistant", "content", wire.write(output))), ObjectNode.class);
                if (mode.equals("tool")) message.putArray("tool_calls").addObject().put("id", "forbidden");
                byte[] response = wire.write(Map.of("model", "synthetic-explanation-v1", "usage", Map.of("prompt_tokens", 8, "completion_tokens", 4, "total_tokens", 12), "choices", List.of(Map.of("finish_reason", mode.equals("truncated") ? "length" : "stop", "message", message)))).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(mode.equals("http-error") ? 503 : 200, response.length);
                try { exchange.getResponseBody().write(response); } finally { exchange.close(); }
            }); server.start(); return server;
        } catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
    }
}
