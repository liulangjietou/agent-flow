package io.agentflow.finance;

import static org.assertj.core.api.Assertions.assertThat;

import io.agentflow.approval.model.ApplicationStatus;
import io.agentflow.finance.FinanceConsistency.Kind;
import io.agentflow.finance.FinanceConsistency.Occupancy;
import io.agentflow.finance.FinanceConsistency.Reason;
import io.agentflow.finance.FinanceConsistency.Stage;
import io.agentflow.procurement.SupplierPayableHoldOperation;
import io.agentflow.procurement.SupplierPayableSettlementOperation;
import io.agentflow.procurement.SupplierPaymentOperation;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 正常保留与真正残留必须分开，没有结论时不能当作已办成。
 * @author owlzhangfq@gmail.com
 */
class FinanceConsistencyTest {
    @Test
    void legalRetentionProducesNoFinding() {
        for (var status : List.of(ApplicationStatus.IN_APPROVAL, ApplicationStatus.RETURNED, ApplicationStatus.WITHDRAWN, ApplicationStatus.APPROVED)) {
            assertThat(FinanceConsistency.occupancy(new Occupancy(status, 2, 2, true, false))).as(status.name()).isEmpty();
            assertThat(FinanceConsistency.occupancy(new Occupancy(status, 2, null, true, false))).as(status.name()).contains(Reason.RESERVATION_MISSING);
        }
        assertThat(FinanceConsistency.occupancy(new Occupancy(ApplicationStatus.APPROVED, 1, null, true, true))).isEmpty();
        assertThat(FinanceConsistency.occupancy(new Occupancy(ApplicationStatus.DRAFT, null, null, true, false))).isEmpty();
    }

    @Test
    void stoppedDocumentsMustNotKeepAnOccupancyOrAuthorization() {
        for (var status : List.of(ApplicationStatus.REJECTED, ApplicationStatus.CANCELLED, ApplicationStatus.REVOKED)) {
            assertThat(FinanceConsistency.occupancy(new Occupancy(status, 1, null, true, false))).isEmpty();
            assertThat(FinanceConsistency.occupancy(new Occupancy(status, 1, 1, true, false))).contains(Reason.RESERVATION_NOT_RELEASED);
            assertThat(FinanceConsistency.authorization(status, true)).contains(Reason.AUTHORIZED_AFTER_STOP);
            assertThat(FinanceConsistency.authorization(status, false)).isEmpty();
        }
    }

    @Test
    void theOwnerOfAnOccupancyIsCheckedBeforeItsLifecycle() {
        assertThat(FinanceConsistency.occupancy(new Occupancy(ApplicationStatus.REJECTED, 1, 1, false, false))).contains(Reason.RESERVATION_BINDING_MISMATCH);
        assertThat(FinanceConsistency.occupancy(new Occupancy(ApplicationStatus.DRAFT, null, 1, true, false))).contains(Reason.RESERVATION_BINDING_MISMATCH);
        assertThat(FinanceConsistency.occupancy(new Occupancy(ApplicationStatus.APPROVED, 2, 1, true, false))).contains(Reason.RESERVATION_ROUND_MISMATCH);
    }

    @Test
    void waitingForAuthorizationIsNotAFault() {
        assertThat(FinanceConsistency.authorization(ApplicationStatus.APPROVED, false)).contains(Reason.AUTHORIZATION_PENDING);
        assertThat(Reason.AUTHORIZATION_PENDING.kind()).isEqualTo(Kind.WAITING_AUTHORIZATION);
        assertThat(FinanceConsistency.authorization(ApplicationStatus.IN_APPROVAL, false)).isEmpty();
    }

    @Test
    void everyStoredOperationStateHasADeliberateConclusion() {
        // 查询中说明结果还没有确认，与 UNKNOWN 同属未知；其余状态都应有明确归类。
        var unresolved = List.of("UNKNOWN", "QUERYING");
        for (var status : SupplierPayableHoldOperation.Status.values()) assertThat(FinanceConsistency.operation(Stage.HOLD, status.name()) == Reason.RESULT_UNKNOWN).as("HOLD " + status).isEqualTo(unresolved.contains(status.name()));
        for (var status : SupplierPaymentOperation.Status.values()) assertThat(FinanceConsistency.operation(Stage.PAYMENT, status.name()) == Reason.RESULT_UNKNOWN).as("PAYMENT " + status).isEqualTo(unresolved.contains(status.name()));
        for (var status : PaymentOperation.Status.values()) assertThat(FinanceConsistency.operation(Stage.PAYMENT, status.name()) == Reason.RESULT_UNKNOWN).as("EXPENSE " + status).isEqualTo(unresolved.contains(status.name()));
        for (var status : SupplierPayableSettlementOperation.Status.values()) assertThat(FinanceConsistency.operation(Stage.SETTLEMENT, status.name()) == Reason.RESULT_UNKNOWN).as("SETTLEMENT " + status).isEqualTo(unresolved.contains(status.name()));
        assertThat(FinanceConsistency.operation(Stage.PAYMENT, "FUTURE_STATE").kind()).isEqualTo(Kind.UNKNOWN_RESULT);
        assertThat(FinanceConsistency.operation(Stage.HOLD, "HELD")).isEqualTo(Reason.AWAITING_CASHIER);
        assertThat(FinanceConsistency.operation(Stage.PAYMENT, "RECONCILING").kind()).isEqualTo(Kind.MISMATCH);
        assertThat(FinanceConsistency.operation(Stage.PAYMENT, "FAILED").kind()).isEqualTo(Kind.ACTION_REQUIRED);
    }
}
