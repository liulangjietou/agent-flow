package io.agentflow.approval.operations;

import static io.agentflow.approval.operations.ApprovalDiagnosis.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 诊断归类只依据事实：查不全不等于没有，正常等待不等于异常。
 * @author owlzhangfq@gmail.com
 */
class ApprovalDiagnosisTest {
    private static final Instant NOW = Instant.parse("2026-12-23T08:00:00Z");

    @Test
    void someoneWhoCanActIsOnlyReportedWhenTheDeadlineHasPassed() {
        assertThat(task(facts(null, true, true, List.of("bob"), List.of("bob"), false, null), NOW)).isEmpty();
        assertThat(task(facts("bob", false, true, List.of("bob"), List.of("bob"), false, NOW.plusMillis(1)), NOW)).isEmpty();
        assertThat(task(facts("bob", false, true, List.of("bob"), List.of("bob"), false, NOW), NOW)).contains(Reason.TASK_OVERDUE);
        // 目录查不全，但已找到能办理的人时结论成立。
        assertThat(task(facts(null, true, false, List.of("bob"), List.of("bob"), false, null), NOW)).isEmpty();
    }

    @Test
    void anEmptyListNamesTheActualCauseAndStaysUnverifiedWhenTheDirectoryIsIncomplete() {
        assertThat(task(facts(null, false, false, List.of(), List.of(), false, null), NOW)).contains(Reason.NO_CANDIDATE);
        assertThat(task(facts(null, true, false, List.of(), List.of(), false, NOW.minusSeconds(1)), NOW)).contains(Reason.DIRECTORY_UNRESOLVED);
        assertThat(task(facts("manager", false, true, List.of(), List.of(), false, NOW.minusSeconds(1)), NOW)).contains(Reason.ASSIGNEE_INELIGIBLE);
        assertThat(task(facts(null, true, true, List.of(), List.of(), false, null), NOW)).contains(Reason.CANDIDATES_INELIGIBLE);
        assertThat(task(facts(null, true, true, List.of("alice"), List.of(), false, null), NOW)).contains(Reason.RESPONSIBILITY_EXCLUDED);
        assertThat(task(facts(null, true, true, List.of("alice"), List.of(), true, null), NOW)).contains(Reason.PROXY_MAY_ACT);
        assertThat(Reason.PROXY_MAY_ACT.kind()).isEqualTo(Kind.UNVERIFIED);
        assertThat(Reason.DIRECTORY_UNRESOLVED.kind()).isEqualTo(Kind.UNVERIFIED);
    }

    @Test
    void instanceStateIsCheckedBeforeTasksInAFixedOrder() {
        assertThat(instance(new InstanceFacts(false, false, true, false, false, false))).contains(Reason.ROUND_MISSING);
        assertThat(instance(new InstanceFacts(true, false, true, true, true, false))).contains(Reason.ROUND_ENDED);
        assertThat(instance(new InstanceFacts(true, true, true, false, false, false))).contains(Reason.INSTANCE_MISSING);
        assertThat(instance(new InstanceFacts(true, true, true, true, false, false))).contains(Reason.INSTANCE_MISBOUND);
        assertThat(instance(new InstanceFacts(true, true, false, true, true, true))).contains(Reason.PARENT_ENDED);
        assertThat(instance(new InstanceFacts(true, true, true, true, true, true))).contains(Reason.PAUSED);
        assertThat(instance(new InstanceFacts(true, true, true, true, true, false))).isEmpty();
    }

    @Test
    void waitingIsNormalUnlessTheRecordedOperationSaysOtherwise() {
        for (String status : List.of("QUEUED", "EXECUTING", "QUERYING", "APPLIED")) assertThat(service(status).kind()).isEqualTo(Kind.WAITING);
        assertThat(service("UNKNOWN").kind()).isEqualTo(Kind.UNVERIFIED);
        assertThat(service("REJECTED").kind()).isEqualTo(Kind.STATE_MISMATCH);
        assertThat(service("CANCELLED").kind()).isEqualTo(Kind.STATE_MISMATCH);
        assertThat(idle(0).kind()).isEqualTo(Kind.UNVERIFIED);
        assertThat(idle(2).kind()).isEqualTo(Kind.STATE_MISMATCH);
        for (Reason reason : List.of(Reason.PAUSED, Reason.TIMER, Reason.EVENT, Reason.CHILD_PROCESS)) assertThat(reason.kind()).isEqualTo(Kind.WAITING);
    }

    private static TaskFacts facts(String assignee, boolean candidates, boolean resolved, List<String> eligible, List<String> allowed, boolean proxied, Instant dueAt) {
        return new TaskFacts(assignee, candidates, resolved, eligible, allowed, proxied, dueAt);
    }
}
