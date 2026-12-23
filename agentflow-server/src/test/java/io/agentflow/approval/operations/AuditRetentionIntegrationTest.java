package io.agentflow.approval.operations;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.approval.workspace.WorkspaceReadPort;
import io.agentflow.auth.AuthService;
import io.agentflow.common.Actor;
import io.agentflow.common.JsonUtil;
import io.agentflow.definition.DefinitionApplicationService;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.flowable.engine.TaskService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static io.agentflow.definition.DefinitionModels.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 归档只改变审计事件的存放位置，不改变参与人的已办、读取资格和管理员看到的历史。
 * @author owlzhangfq@gmail.com
 */
@SpringBootTest(properties = {"agentflow.auth.demo-enabled=true", "agentflow.auth.demo-tenant=demo"})
@AutoConfigureMockMvc
class AuditRetentionIntegrationTest {
    private static final int RETENTION_DAYS = 30;
    private static final Actor ADMIN = new Actor("demo", "admin", Set.of("ADMIN"));

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getenv().getOrDefault("AGENTFLOW_AUDIT_RETENTION_URL", "jdbc:h2:mem:audit-retention;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000"));
        registry.add("spring.datasource.driver-class-name", () -> System.getenv().getOrDefault("AGENTFLOW_AUDIT_RETENTION_DRIVER", "org.h2.Driver"));
        registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("AGENTFLOW_AUDIT_RETENTION_USER", "sa"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("AGENTFLOW_AUDIT_RETENTION_PASSWORD", ""));
    }

    @Autowired MockMvc mvc;
    @Autowired AuthService auth;
    @Autowired JsonUtil json;
    @Autowired DefinitionApplicationService definitions;
    @Autowired TaskService tasks;
    @Autowired JdbcTemplate jdbc;
    @Autowired AuditRetentionService retention;
    @Autowired WorkspaceReadPort workspace;

    @Test
    void eventsOfAnApplicationStillInApprovalStayHotAndVisible() throws Exception {
        var application = submitted(); act(application, "manager", "TRANSFER", "bob", 2);
        age(application, 40);
        retention.runForTenant(ADMIN, RETENTION_DAYS);
        assertThat(cold(application)).isZero(); assertThat(hot(application)).isPositive();
        assertHandled(application, "manager", 1); assertDetail(application, "manager", 200);
        act(application, "bob", "APPROVE", null, 3);
        assertThat(detail(application, "alice").path("status").asText()).isEqualTo("APPROVED");
    }

    @Test
    void archivedEventsKeepHandledRecordsDetailsAuditExportAndStatistics() throws Exception {
        var application = submitted(); act(application, "manager", "TRANSFER", "bob", 2); act(application, "bob", "APPROVE", null, 3);
        age(application, 40);
        var history = history(application); var sla = sla(application); var searched = search(application);
        assertThat(history).isNotEmpty(); assertThat(searched).hasSize(4);
        assertThat(sla.path("unrecordedDecisionTasks").asLong()).isZero();

        var run = retention.runForTenant(ADMIN, RETENTION_DAYS);
        assertThat(run.archivedCount()).isGreaterThanOrEqualTo(4);
        assertThat(hot(application)).isZero(); assertThat(cold(application)).isEqualTo(4);

        assertHandled(application, "manager", 1); assertHandled(application, "bob", 1); assertHandled(application, "employee", 0);
        assertDetail(application, "manager", 200); assertDetail(application, "bob", 200); assertDetail(application, "employee", 404);
        assertThat(history(application)).isEqualTo(history); assertThat(sla(application)).isEqualTo(sla); assertThat(search(application)).isEqualTo(searched);
        assertThat(participantSearch(application, "manager")).isEqualTo(1); assertThat(participantSearch(application, "employee")).isZero();
        var csv = mvc.perform(get("/api/v1/operations/audit/export.csv?applicationId=" + application.id()).header("Authorization", token("admin")))
                .andReturn();
        String content = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(csv)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(content.lines().filter(line -> line.contains(application.id()))).hasSize(4);

        var foreign = new Actor("other-tenant", "manager", Set.of("ADMIN", "APPROVER"));
        assertThat(workspace.handled(foreign, new WorkspaceReadPort.Query(false, application.businessNo(), "", "", 30, null, null))).isEmpty();
        assertThat(((io.agentflow.approval.service.ApplicationParticipantPort) workspace).isParticipant("demo", UUID.fromString(application.id()), foreign)).isFalse();
        // 普通参与人仍不能借归档读取管理员审计。
        mvc.perform(get("/api/v1/operations/audit?applicationId=" + application.id()).header("Authorization", token("manager"))).andExpect(status().isForbidden());
    }

    @Test
    void sameTimestampPagesStayCompleteAcrossHotAndColdRecords() throws Exception {
        var application = submitted();
        act(application, "manager", "TRANSFER", "bob", 2); act(application, "bob", "TRANSFER", "manager", 3); act(application, "manager", "DELEGATE", "bob", 4);
        act(application, "bob", "RESOLVE", null, 5); act(application, "manager", "RETURN", null, 6);
        jdbc.update("UPDATE audit_event SET occurred_at=TIMESTAMP '2026-01-01 00:00:00' WHERE application_id=?", application.id());
        var expected = page(application, null, 100).ids(); assertThat(expected).hasSize(3);
        // 模拟升级前已经搬入归档表的一条，其余仍在热表。
        moveToArchive(expected.get(1));
        assertThat(hot(application)).isPositive(); assertThat(cold(application)).isEqualTo(1);
        var seen = new ArrayList<String>(); String cursor = null;
        do {
            var page = page(application, cursor, 1); assertThat(page.ids()).hasSize(1);
            seen.addAll(page.ids()); cursor = page.next();
        } while (cursor != null);
        assertThat(seen).containsExactlyElementsOf(expected);
    }

    @Test
    void recordsArchivedBeforeTheUpgradeRestoreAccessWhileStillInApproval() throws Exception {
        var application = submitted(); act(application, "manager", "TRANSFER", "bob", 2);
        for (String id : jdbc.queryForList("SELECT id FROM audit_event WHERE application_id=?", String.class, application.id())) moveToArchive(id);
        assertThat(hot(application)).isZero();
        assertHandled(application, "manager", 1); assertDetail(application, "manager", 200); assertDetail(application, "employee", 404);
        assertThat(search(application)).hasSize(3);
    }

    @Test
    void repeatedAndConcurrentRunsMoveEachEventExactlyOnce() throws Exception {
        String tenant = "retention-" + UUID.randomUUID(); int total = AuditRetentionService.BATCH_SIZE * 2 + 37;
        Timestamp old = Timestamp.from(Instant.now().minus(Duration.ofDays(90)).truncatedTo(ChronoUnit.SECONDS));
        jdbc.batchUpdate("INSERT INTO audit_event(id,tenant_id,event_id,aggregate_type,aggregate_id,aggregate_version,action,actor_id,payload_json,occurred_at) VALUES(?,?,?,'Application',?,1,'SUBMIT','alice','{}',?)",
                java.util.stream.IntStream.range(0, total).mapToObj(index -> new Object[] {UUID.randomUUID().toString(), tenant, UUID.randomUUID().toString(), UUID.randomUUID().toString(), old}).toList());
        var cutoff = Instant.now().minus(Duration.ofDays(RETENTION_DAYS)); var now = Instant.now();
        var start = new CountDownLatch(1); var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> { start.await(); return retention.archiveBatches(tenant, cutoff, now); });
            var second = pool.submit(() -> { start.await(); return retention.archiveBatches(tenant, cutoff, now); });
            start.countDown();
            assertThat(first.get(60, TimeUnit.SECONDS) + second.get(60, TimeUnit.SECONDS)).isEqualTo(total);
        } finally { pool.shutdownNow(); }
        assertThat(count("audit_event", tenant)).isZero(); assertThat(count("audit_event_archive", tenant)).isEqualTo(total);
        assertThat(retention.archiveBatches(tenant, cutoff, now)).isZero();
    }

    @Test
    void aFailedBatchKeepsItsEventsHotAndCanBeRetried() {
        String tenant = "retention-" + UUID.randomUUID(); String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO audit_event(id,tenant_id,event_id,aggregate_type,aggregate_id,aggregate_version,action,actor_id,payload_json,occurred_at) VALUES(?,?,?,'Application',?,1,'SUBMIT','alice','{}',?)",
                id, tenant, UUID.randomUUID().toString(), UUID.randomUUID().toString(), Timestamp.from(Instant.now().minus(Duration.ofDays(90))));
        var cutoff = Instant.now().minus(Duration.ofDays(RETENTION_DAYS));
        jdbc.execute("ALTER TABLE audit_event_archive ADD CONSTRAINT ck_retention_fixture CHECK (id <> '" + id + "')");
        try {
            assertThatThrownBy(() -> retention.archiveBatches(tenant, cutoff, Instant.now())).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertThat(count("audit_event", tenant)).isEqualTo(1); assertThat(count("audit_event_archive", tenant)).isZero();
        } finally { jdbc.execute("ALTER TABLE audit_event_archive DROP CONSTRAINT ck_retention_fixture"); }
        assertThat(retention.archiveBatches(tenant, cutoff, Instant.now())).isEqualTo(1);
    }

    private void moveToArchive(String id) {
        jdbc.update("INSERT INTO audit_event_archive(id,tenant_id,event_id,aggregate_type,aggregate_id,aggregate_version,application_id,action,actor_id,payload_json,occurred_at,archived_at)"
                + " SELECT id,tenant_id,event_id,aggregate_type,aggregate_id,aggregate_version,application_id,action,actor_id,payload_json,occurred_at,CURRENT_TIMESTAMP FROM audit_event WHERE id=?", id);
        jdbc.update("DELETE FROM audit_event WHERE id=?", id);
    }
    private void age(Application application, int days) {
        jdbc.update("UPDATE audit_event SET occurred_at=? WHERE application_id=?", Timestamp.from(Instant.now().minus(Duration.ofDays(days)).truncatedTo(ChronoUnit.SECONDS)), application.id());
    }
    private int hot(Application application) { return jdbc.queryForObject("SELECT COUNT(*) FROM audit_event WHERE application_id=?", Integer.class, application.id()); }
    private int cold(Application application) { return jdbc.queryForObject("SELECT COUNT(*) FROM audit_event_archive WHERE application_id=?", Integer.class, application.id()); }
    private int count(String table, String tenant) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE tenant_id=?", Integer.class, tenant); }

    private void assertHandled(Application application, String user, int size) throws Exception {
        assertThat(read("/api/v1/workspace/handled?q=" + application.businessNo(), user).path("items")).hasSize(size);
    }
    private void assertDetail(Application application, String user, int expected) throws Exception {
        mvc.perform(get("/api/v1/applications/" + application.id()).header("Authorization", token(user))).andExpect(status().is(expected));
    }
    private JsonNode detail(Application application, String user) throws Exception { return read("/api/v1/applications/" + application.id(), user); }
    private JsonNode history(Application application) throws Exception { return read("/api/v1/applications/" + application.id() + "/audit", "alice").path("items"); }
    private JsonNode search(Application application) throws Exception { return read("/api/v1/operations/audit?applicationId=" + application.id(), "admin").path("items"); }
    private JsonNode sla(Application application) throws Exception { return read("/api/v1/operations/approvals?processKey=" + application.processKey(), "admin").path("sla"); }
    private int participantSearch(Application application, String user) throws Exception {
        return read("/api/v1/applications/search?q=" + application.businessNo(), user).path("items").size();
    }
    private Page page(Application application, String cursor, int limit) throws Exception {
        var page = read("/api/v1/workspace/handled?limit=" + limit + "&q=" + application.businessNo() + (cursor == null ? "" : "&cursor=" + cursor), "manager");
        return new Page(page.path("items").findValuesAsText("id"), page.path("nextCursor").isTextual() ? page.path("nextCursor").asText() : null);
    }

    private Application submitted() throws Exception {
        String key = "retention-" + UUID.randomUUID();
        var definition = definitions.create("demo", key, "归档验证流程", new Graph(List.of(new Node("start", "开始", NodeType.START, Map.of()),
                new Node("review", "经理审批", NodeType.USER_TASK, Map.of("assigneeRule", "user:manager")), new Node("end", "结束", NodeType.END, Map.of())),
                List.of(new Edge("begin", "start", "review", ""), new Edge("finish", "review", "end", ""))));
        definitions.publish(ADMIN, definition.id(), 0, "归档验证发布");
        String businessNo = "RET-" + UUID.randomUUID();
        var created = write("/api/v1/applications", "alice", Map.of("businessNo", businessNo, "processKey", key, "definitionVersion", 1, "title", "归档验证", "payload", Map.of()), 201);
        String id = created.path("id").asText();
        write("/api/v1/applications/" + id + "/submit", "alice", Map.of("expectedVersion", 1), 200);
        return new Application(id, businessNo, key);
    }
    private void act(Application application, String actor, String action, String target, long version) throws Exception {
        String task = tasks.createTaskQuery().processVariableValueEquals("applicationId", application.id()).singleResult().getId();
        var body = new HashMap<String, Object>(Map.of("action", action, "expectedVersion", version, "comment", "实际处理说明"));
        if (target != null) body.put("targetUser", target);
        write("/api/v1/tasks/" + task + "/actions", actor, body, 200);
    }
    private String token(String user) { return "Bearer " + auth.login("demo", user, "demo").token(); }
    private JsonNode read(String path, String user) throws Exception {
        return json.read(mvc.perform(get(path).header("Authorization", token(user))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8), JsonNode.class);
    }
    private JsonNode write(String path, String user, Object body, int expected) throws Exception {
        return json.read(mvc.perform(post(path).header("Authorization", token(user)).header("Idempotency-Key", UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON).content(json.write(body))).andExpect(status().is(expected))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8), JsonNode.class);
    }

    /** @author owlzhangfq@gmail.com */
    private record Application(String id, String businessNo, String processKey) { }

    /** @author owlzhangfq@gmail.com */
    private record Page(List<String> ids, String next) { }
}
