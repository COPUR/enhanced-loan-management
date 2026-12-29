package com.loanmanagement.runtime.repayment;

import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Locked red-first acceptance & unit test suite for ELMS-147:
 * Loan repayment schedule reconciliation and principal-interest balance check.
 */
class LoanRepaymentScheduleReconciliationGuardTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-29T23:25:00Z"), ZoneOffset.UTC);

    @Test
    void repaymentAllocationSplitsInterestAndPrincipalAndReconcilesBalanceAtomically() {
        InMemoryLoanRepaymentScheduleStore store = new InMemoryLoanRepaymentScheduleStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new LoanRepaymentLedgerRecord(
                TENANT_A,
                loanId,
                new BigDecimal("10000.00"),
                new BigDecimal("10000.00"),
                new BigDecimal("350.00"),
                "AED",
                RepaymentScheduleStatus.ACTIVE,
                List.of(
                        new ScheduleInstallmentRecord(1, new BigDecimal("5000.00"), new BigDecimal("350.00"), BigDecimal.ZERO, BigDecimal.ZERO, false),
                        new ScheduleInstallmentRecord(2, new BigDecimal("5000.00"), new BigDecimal("175.00"), BigDecimal.ZERO, BigDecimal.ZERO, false)
                ),
                0L
        ));

        LoanRepaymentReconciliationService service = new LoanRepaymentReconciliationService(store, FIXED_CLOCK);

        RepaymentAllocationReceipt receipt = service.allocateRepayment(new RepaymentAllocationRequest(
                TENANT_A,
                loanId,
                "idem-elms-147-001",
                new BigDecimal("5350.00"),
                "AED",
                0L
        ));

        assertThat(receipt.replayed()).isFalse();
        assertThat(receipt.interestAllocated()).isEqualByComparingTo("350.00");
        assertThat(receipt.principalAllocated()).isEqualByComparingTo("5000.00");
        assertThat(receipt.remainingPrincipal()).isEqualByComparingTo("5000.00");
        assertThat(receipt.remainingAccruedInterest()).isEqualByComparingTo("0.00");
        assertThat(receipt.status()).isEqualTo(RepaymentScheduleStatus.ACTIVE);
        assertThat(receipt.newVersion()).isEqualTo(1L);
        assertThat(receipt.outboxEvent().eventType()).isEqualTo("evt.ln.loan.repayment-reconciled.v1");

        ScheduleReconciliationReport report = service.reconcileSchedule(TENANT_A, loanId);
        assertThat(report.reconciled()).isTrue();
        assertThat(report.negativeBalanceDetected()).isFalse();
        assertThat(report.principalDrift()).isEqualByComparingTo("0.00");
        assertThat(report.totalPrincipalPaid()).isEqualByComparingTo("5000.00");
        assertThat(report.remainingPrincipal()).isEqualByComparingTo("5000.00");

        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);
    }

    @Test
    void finalRepaymentSettlesLoanToPaidOffAndReconcilesZeroRemainingBalance() {
        InMemoryLoanRepaymentScheduleStore store = new InMemoryLoanRepaymentScheduleStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new LoanRepaymentLedgerRecord(
                TENANT_A,
                loanId,
                new BigDecimal("5000.00"),
                new BigDecimal("5000.00"),
                new BigDecimal("120.25"),
                "AED",
                RepaymentScheduleStatus.ACTIVE,
                List.of(
                        new ScheduleInstallmentRecord(1, new BigDecimal("5000.00"), new BigDecimal("120.25"), BigDecimal.ZERO, BigDecimal.ZERO, false)
                ),
                0L
        ));

        LoanRepaymentReconciliationService service = new LoanRepaymentReconciliationService(store, FIXED_CLOCK);

        RepaymentAllocationReceipt receipt = service.allocateRepayment(new RepaymentAllocationRequest(
                TENANT_A,
                loanId,
                "idem-elms-147-payoff",
                new BigDecimal("5120.25"),
                "AED",
                0L
        ));

        assertThat(receipt.status()).isEqualTo(RepaymentScheduleStatus.PAID_OFF);
        assertThat(receipt.remainingPrincipal()).isEqualByComparingTo("0.00");
        assertThat(receipt.remainingAccruedInterest()).isEqualByComparingTo("0.00");

        ScheduleReconciliationReport report = service.reconcileSchedule(TENANT_A, loanId);
        assertThat(report.reconciled()).isTrue();
        assertThat(report.totalPrincipalPaid()).isEqualByComparingTo("5000.00");
        assertThat(report.remainingPrincipal()).isEqualByComparingTo("0.00");

        // Subsequent repayment on PAID_OFF loan must fail closed
        assertThatThrownBy(() -> service.allocateRepayment(new RepaymentAllocationRequest(
                TENANT_A,
                loanId,
                "idem-elms-147-after-payoff",
                new BigDecimal("10.00"),
                "AED",
                1L
        ))).isInstanceOf(IllegalStateException.class).hasMessageContaining("ACTIVE");
    }

    @Test
    void duplicateIdempotencyKeyReplaysOriginalReceiptWithoutDoubleAllocation() {
        InMemoryLoanRepaymentScheduleStore store = new InMemoryLoanRepaymentScheduleStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new LoanRepaymentLedgerRecord(
                TENANT_A,
                loanId,
                new BigDecimal("6000.00"),
                new BigDecimal("6000.00"),
                new BigDecimal("200.00"),
                "AED",
                RepaymentScheduleStatus.ACTIVE,
                List.of(
                        new ScheduleInstallmentRecord(1, new BigDecimal("3000.00"), new BigDecimal("200.00"), BigDecimal.ZERO, BigDecimal.ZERO, false),
                        new ScheduleInstallmentRecord(2, new BigDecimal("3000.00"), new BigDecimal("100.00"), BigDecimal.ZERO, BigDecimal.ZERO, false)
                ),
                0L
        ));

        LoanRepaymentReconciliationService service = new LoanRepaymentReconciliationService(store, FIXED_CLOCK);
        RepaymentAllocationRequest req = new RepaymentAllocationRequest(
                TENANT_A,
                loanId,
                "idem-elms-147-replay",
                new BigDecimal("3200.00"),
                "AED",
                0L
        );

        RepaymentAllocationReceipt first = service.allocateRepayment(req);
        RepaymentAllocationReceipt second = service.allocateRepayment(req);

        assertThat(first.replayed()).isFalse();
        assertThat(second.replayed()).isTrue();
        assertThat(second.repaymentId()).isEqualTo(first.repaymentId());
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);
        assertThat(store.findLoan(TENANT_A, loanId).orElseThrow().remainingPrincipal()).isEqualByComparingTo("3000.00");

        assertThatThrownBy(() -> service.allocateRepayment(new RepaymentAllocationRequest(
                TENANT_A,
                loanId,
                "idem-elms-147-replay",
                new BigDecimal("3100.00"),
                "AED",
                0L
        ))).isInstanceOf(IllegalStateException.class).hasMessageContaining("idem-elms-147-replay");
    }

    @Test
    void rejectsOverpaymentFailClosedWithoutMutatingLedgerOrWritingOutbox() {
        InMemoryLoanRepaymentScheduleStore store = new InMemoryLoanRepaymentScheduleStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new LoanRepaymentLedgerRecord(
                TENANT_A,
                loanId,
                new BigDecimal("4000.00"),
                new BigDecimal("4000.00"),
                new BigDecimal("100.00"),
                "AED",
                RepaymentScheduleStatus.ACTIVE,
                List.of(
                        new ScheduleInstallmentRecord(1, new BigDecimal("4000.00"), new BigDecimal("100.00"), BigDecimal.ZERO, BigDecimal.ZERO, false)
                ),
                0L
        ));

        LoanRepaymentReconciliationService service = new LoanRepaymentReconciliationService(store, FIXED_CLOCK);

        assertThatThrownBy(() -> service.allocateRepayment(new RepaymentAllocationRequest(
                TENANT_A,
                loanId,
                "idem-elms-147-overpay",
                new BigDecimal("4100.01"),
                "AED",
                0L
        )))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("overpayment");

        assertThat(store.findLoan(TENANT_A, loanId).orElseThrow().remainingPrincipal()).isEqualByComparingTo("4000.00");
        assertThat(store.findLoan(TENANT_A, loanId).orElseThrow().version()).isEqualTo(0L);
        assertThat(store.findOutboxEvents(TENANT_A)).isEmpty();
    }

    @Test
    void rejectsCorruptedSchedulePrincipalDriftAndNegativeBalanceFailClosed() {
        InMemoryLoanRepaymentScheduleStore store = new InMemoryLoanRepaymentScheduleStore();
        UUID driftedLoanId = UUID.randomUUID();
        store.seedLoan(new LoanRepaymentLedgerRecord(
                TENANT_A,
                driftedLoanId,
                new BigDecimal("10000.00"),
                new BigDecimal("10000.00"),
                new BigDecimal("100.00"),
                "AED",
                RepaymentScheduleStatus.ACTIVE,
                List.of(
                        new ScheduleInstallmentRecord(1, new BigDecimal("4900.00"), new BigDecimal("100.00"), BigDecimal.ZERO, BigDecimal.ZERO, false),
                        new ScheduleInstallmentRecord(2, new BigDecimal("5000.00"), new BigDecimal("50.00"), BigDecimal.ZERO, BigDecimal.ZERO, false)
                ),
                0L
        ));

        LoanRepaymentReconciliationService service = new LoanRepaymentReconciliationService(store, FIXED_CLOCK);

        assertThatThrownBy(() -> service.allocateRepayment(new RepaymentAllocationRequest(
                TENANT_A,
                driftedLoanId,
                "idem-elms-147-drift",
                new BigDecimal("1000.00"),
                "AED",
                0L
        )))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("drift");

        ScheduleReconciliationReport driftReport = service.reconcileSchedule(TENANT_A, driftedLoanId);
        assertThat(driftReport.reconciled()).isFalse();
        assertThat(driftReport.principalDrift()).isEqualByComparingTo("100.00");

        UUID negativeLoanId = UUID.randomUUID();
        store.seedLoan(new LoanRepaymentLedgerRecord(
                TENANT_A,
                negativeLoanId,
                new BigDecimal("1000.00"),
                new BigDecimal("-5.00"),
                BigDecimal.ZERO,
                "AED",
                RepaymentScheduleStatus.ACTIVE,
                List.of(
                        new ScheduleInstallmentRecord(1, new BigDecimal("1000.00"), BigDecimal.ZERO, new BigDecimal("1005.00"), BigDecimal.ZERO, true)
                ),
                1L
        ));

        ScheduleReconciliationReport negReport = service.reconcileSchedule(TENANT_A, negativeLoanId);
        assertThat(negReport.reconciled()).isFalse();
        assertThat(negReport.negativeBalanceDetected()).isTrue();
    }

    @Test
    void rejectsMalformedRequestsStaleVersionsAndCrossTenantAccessFailClosed() {
        InMemoryLoanRepaymentScheduleStore store = new InMemoryLoanRepaymentScheduleStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new LoanRepaymentLedgerRecord(
                TENANT_A,
                loanId,
                new BigDecimal("2000.00"),
                new BigDecimal("2000.00"),
                new BigDecimal("50.00"),
                "AED",
                RepaymentScheduleStatus.ACTIVE,
                List.of(
                        new ScheduleInstallmentRecord(1, new BigDecimal("2000.00"), new BigDecimal("50.00"), BigDecimal.ZERO, BigDecimal.ZERO, false)
                ),
                0L
        ));

        LoanRepaymentReconciliationService service = new LoanRepaymentReconciliationService(store, FIXED_CLOCK);

        assertThatThrownBy(() -> new RepaymentAllocationRequest(TENANT_A, loanId, " ", new BigDecimal("100.00"), "AED", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAllocationRequest(TENANT_A, loanId, "idem-zero", BigDecimal.ZERO, "AED", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAllocationRequest(TENANT_A, loanId, "idem-ccy", new BigDecimal("100.00"), "AE", 0L))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> service.allocateRepayment(new RepaymentAllocationRequest(
                TENANT_A, loanId, "idem-usd", new BigDecimal("100.00"), "USD", 0L
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("currency");

        assertThatThrownBy(() -> service.allocateRepayment(new RepaymentAllocationRequest(
                TENANT_A, UUID.randomUUID(), "idem-missing", new BigDecimal("100.00"), "AED", 0L
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not found");

        assertThatThrownBy(() -> service.allocateRepayment(new RepaymentAllocationRequest(
                TENANT_A, loanId, "idem-stale", new BigDecimal("100.00"), "AED", 42L
        ))).isInstanceOf(OptimisticLockingFailureException.class);

        assertThatThrownBy(() -> service.allocateRepayment(new RepaymentAllocationRequest(
                TENANT_B, loanId, "idem-xtenant", new BigDecimal("100.00"), "AED", 0L
        ))).isInstanceOf(SecurityException.class).hasMessageContaining("tenant");

        assertThatThrownBy(() -> service.reconcileSchedule(TENANT_B, loanId))
                .isInstanceOf(SecurityException.class).hasMessageContaining("tenant");

        assertThat(store.findOutboxEvents(TENANT_A)).isEmpty();
        assertThat(store.findOutboxEvents(TENANT_B)).isEmpty();
    }

    @Test
    void flywayRlsMigrationFeatureAndChoreographyRefAreCompliant() throws IOException {
        Path migration = Path.of("lending-runtime/src/main/resources/db/migration/V1__lend_repayment_schedule_reconciliation_rls.sql");
        if (!Files.exists(migration)) {
            migration = Path.of("src/main/resources/db/migration/V1__lend_repayment_schedule_reconciliation_rls.sql");
        }
        assertThat(migration).exists();
        String sql = Files.readString(migration);
        assertThat(sql).contains("PRIMARY KEY (tenant_id, id)");
        assertThat(sql).contains("CHECK (remaining_principal >= 0)");
        assertThat(sql).contains("ENABLE ROW LEVEL SECURITY");
        assertThat(sql).contains("FORCE ROW LEVEL SECURITY");
        assertThat(sql).contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid");
        assertThat(sql).contains("evt.ln.loan.repayment-reconciled.v1");

        Path feature = Path.of("src/test/resources/features/lend/loan_repayment_schedule_reconciliation_guard.feature");
        if (!Files.exists(feature)) {
            feature = Path.of("../src/test/resources/features/lend/loan_repayment_schedule_reconciliation_guard.feature");
        }
        assertThat(feature).exists();
        assertThat(Files.readString(feature)).contains("ELMS-147");

        Path choreography = Path.of("docs/architecture/README.md");
        if (!Files.exists(choreography)) {
            choreography = Path.of("../docs/architecture/README.md");
        }
        assertThat(choreography).exists();
    }
}
