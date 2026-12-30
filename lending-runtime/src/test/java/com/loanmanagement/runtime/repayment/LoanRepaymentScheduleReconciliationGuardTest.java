package com.loanmanagement.runtime.repayment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;

/**
 * Locked RED-first verification suite for ELMS-159:
 * Loan repayment schedule reconciliation and principal-interest balance check.
 */
class LoanRepaymentScheduleReconciliationGuardTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-30T11:30:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    private InMemoryLoanRepaymentScheduleStore store;
    private LoanRepaymentReconciliationService service;
    private UUID tenantA;
    private UUID tenantB;
    private UUID loanId;

    @BeforeEach
    void setUp() {
        store = new InMemoryLoanRepaymentScheduleStore();
        service = new LoanRepaymentReconciliationService(store, FIXED_CLOCK);
        tenantA = UUID.fromString("11111111-1111-1111-1111-111111111159");
        tenantB = UUID.fromString("22222222-2222-2222-2222-222222222259");
        loanId = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaa159");
        store.saveLoan(sampleActiveLoan(tenantA, loanId));
    }

    @Test
    void repaymentAllocationSplitsInterestFirstThenPrincipalAndEmitsOutbox() {
        RepaymentAllocationRequest request = new RepaymentAllocationRequest(
                tenantA,
                loanId,
                "idem-repay-159-001",
                new BigDecimal("550.00"),
                "USD",
                0L,
                FIXED_NOW);

        RepaymentAllocationReceipt receipt = service.applyRepayment(request);

        assertThat(receipt.idempotentReplay()).isFalse();
        assertThat(receipt.totalApplied()).isEqualByComparingTo("550.00");
        assertThat(receipt.interestApplied()).isEqualByComparingTo("50.00");
        assertThat(receipt.principalApplied()).isEqualByComparingTo("500.00");
        assertThat(receipt.remainingPrincipalAfter()).isEqualByComparingTo("500.00");
        assertThat(receipt.remainingInterestAfter()).isEqualByComparingTo("30.00");
        assertThat(receipt.statusAfter()).isEqualTo(RepaymentScheduleStatus.ACTIVE);
        assertThat(receipt.versionAfter()).isEqualTo(1L);
        assertThat(receipt.reconciliationReport().balanced()).isTrue();
        assertThat(receipt.reconciliationReport().driftAmount()).isEqualByComparingTo("0.00");

        LoanRepaymentLedgerRecord updated = store.findLoan(tenantA, loanId).orElseThrow();
        assertThat(updated.remainingPrincipal()).isEqualByComparingTo("500.00");
        assertThat(updated.totalPrincipalPaid()).isEqualByComparingTo("500.00");
        assertThat(updated.totalInterestPaid()).isEqualByComparingTo("50.00");
        assertThat(updated.installments().get(0).settled()).isTrue();
        assertThat(updated.installments().get(1).settled()).isFalse();

        List<RepaymentOutboxEvent> outbox = store.listOutbox(tenantA);
        assertThat(outbox).hasSize(1);
        assertThat(outbox.get(0).eventId()).isEqualTo(receipt.outboxEventId());
        assertThat(outbox.get(0).eventType())
                .isEqualTo(RepaymentOutboxEvent.EVENT_TYPE_REPAYMENT_RECONCILED);
        assertThat(outbox.get(0).payloadJson()).contains("\"interestApplied\":\"50.00\"");
        assertThat(outbox.get(0).payloadJson()).contains("\"principalApplied\":\"500.00\"");
    }

    @Test
    void fullPayoffMarksLoanPaidOffAndRejectsSubsequentRepayment() {
        RepaymentAllocationReceipt first = service.applyRepayment(new RepaymentAllocationRequest(
                tenantA, loanId, "idem-payoff-159-1", new BigDecimal("550.00"), "USD", 0L, FIXED_NOW));
        assertThat(first.statusAfter()).isEqualTo(RepaymentScheduleStatus.ACTIVE);

        RepaymentAllocationReceipt finalPayoff = service.applyRepayment(new RepaymentAllocationRequest(
                tenantA, loanId, "idem-payoff-159-2", new BigDecimal("530.00"), "USD", 1L, FIXED_NOW));
        assertThat(finalPayoff.interestApplied()).isEqualByComparingTo("30.00");
        assertThat(finalPayoff.principalApplied()).isEqualByComparingTo("500.00");
        assertThat(finalPayoff.remainingPrincipalAfter()).isEqualByComparingTo("0.00");
        assertThat(finalPayoff.remainingInterestAfter()).isEqualByComparingTo("0.00");
        assertThat(finalPayoff.statusAfter()).isEqualTo(RepaymentScheduleStatus.PAID_OFF);
        assertThat(finalPayoff.versionAfter()).isEqualTo(2L);
        assertThat(store.listOutbox(tenantA)).hasSize(2);

        assertThatThrownBy(() -> service.applyRepayment(new RepaymentAllocationRequest(
                tenantA, loanId, "idem-payoff-159-3", new BigDecimal("10.00"), "USD", 2L, FIXED_NOW)))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("PAID_OFF")
                .extracting(ex -> ((RepaymentBalanceDriftException) ex).reasonCode())
                .isEqualTo("LOAN_ALREADY_PAID_OFF");

        assertThat(store.listOutbox(tenantA)).hasSize(2);
    }

    @Test
    void idempotencyReplayReturnsOriginalReceiptAndPayloadMismatchFailsClosed() {
        RepaymentAllocationRequest original = new RepaymentAllocationRequest(
                tenantA, loanId, "idem-shared-159", new BigDecimal("200.00"), "USD", 0L, FIXED_NOW);
        RepaymentAllocationReceipt first = service.applyRepayment(original);
        assertThat(first.interestApplied()).isEqualByComparingTo("50.00");
        assertThat(first.principalApplied()).isEqualByComparingTo("150.00");

        RepaymentAllocationReceipt replay = service.applyRepayment(original);
        assertThat(replay.idempotentReplay()).isTrue();
        assertThat(replay.outboxEventId()).isEqualTo(first.outboxEventId());
        assertThat(replay.remainingPrincipalAfter()).isEqualByComparingTo("850.00");
        assertThat(store.listOutbox(tenantA)).hasSize(1);

        RepaymentAllocationRequest conflicting = new RepaymentAllocationRequest(
                tenantA, loanId, "idem-shared-159", new BigDecimal("250.00"), "USD", 0L, FIXED_NOW);
        assertThatThrownBy(() -> service.applyRepayment(conflicting))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .extracting(ex -> ((RepaymentBalanceDriftException) ex).reasonCode())
                .isEqualTo("IDEMPOTENCY_PAYLOAD_CONFLICT");

        LoanRepaymentLedgerRecord ledgerAfter = store.findLoan(tenantA, loanId).orElseThrow();
        assertThat(ledgerAfter.remainingPrincipal()).isEqualByComparingTo("850.00");
        assertThat(ledgerAfter.version()).isEqualTo(1L);
    }

    @Test
    void overpaymentExceedingPayoffFailsClosedWithoutMutatingLedgerOrOutbox() {
        RepaymentAllocationRequest overpayment = new RepaymentAllocationRequest(
                tenantA, loanId, "idem-overpay-159", new BigDecimal("1080.01"), "USD", 0L, FIXED_NOW);

        assertThatThrownBy(() -> service.applyRepayment(overpayment))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .extracting(ex -> ((RepaymentBalanceDriftException) ex).reasonCode())
                .isEqualTo("OVERPAYMENT_EXCEEDS_PAYOFF");

        LoanRepaymentLedgerRecord untouched = store.findLoan(tenantA, loanId).orElseThrow();
        assertThat(untouched.remainingPrincipal()).isEqualByComparingTo("1000.00");
        assertThat(untouched.totalPrincipalPaid()).isEqualByComparingTo("0.00");
        assertThat(untouched.version()).isEqualTo(0L);
        assertThat(store.listOutbox(tenantA)).isEmpty();
    }

    @Test
    void scheduleBalanceDriftAndNegativeBalanceFailClosedDuringReconciliation() {
        UUID driftedLoanId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbb159");
        LoanRepaymentLedgerRecord drifted = new LoanRepaymentLedgerRecord(
                tenantA,
                driftedLoanId,
                "USD",
                new BigDecimal("1000.00"),
                new BigDecimal("950.00"),
                new BigDecimal("80.00"),
                BigDecimal.ZERO.setScale(2),
                BigDecimal.ZERO.setScale(2),
                RepaymentScheduleStatus.ACTIVE,
                0L,
                List.of(
                        new ScheduleInstallmentRecord(1, new BigDecimal("500.00"), new BigDecimal("50.00"),
                                BigDecimal.ZERO.setScale(2), BigDecimal.ZERO.setScale(2), false),
                        new ScheduleInstallmentRecord(2, new BigDecimal("500.00"), new BigDecimal("30.00"),
                                BigDecimal.ZERO.setScale(2), BigDecimal.ZERO.setScale(2), false)),
                FIXED_NOW);
        store.saveLoan(drifted);

        ScheduleReconciliationReport driftReport = service.reconcile(drifted);
        assertThat(driftReport.balanced()).isFalse();
        assertThat(driftReport.driftAmount()).isEqualByComparingTo("-50.00");

        assertThatThrownBy(() -> service.applyRepayment(new RepaymentAllocationRequest(
                tenantA, driftedLoanId, "idem-drift-159", new BigDecimal("100.00"), "USD", 0L, FIXED_NOW)))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .extracting(ex -> ((RepaymentBalanceDriftException) ex).reasonCode())
                .isEqualTo("PRE_REPAYMENT_BALANCE_DRIFT");

        LoanRepaymentLedgerRecord negativeLedger = new LoanRepaymentLedgerRecord(
                tenantA,
                UUID.fromString("cccccccc-cccc-cccc-cccc-ccccccccc159"),
                "USD",
                new BigDecimal("1000.00"),
                new BigDecimal("-10.00"),
                new BigDecimal("80.00"),
                BigDecimal.ZERO.setScale(2),
                new BigDecimal("1010.00"),
                RepaymentScheduleStatus.ACTIVE,
                0L,
                List.of(new ScheduleInstallmentRecord(1, new BigDecimal("1000.00"), new BigDecimal("80.00"),
                        new BigDecimal("1000.00"), new BigDecimal("80.00"), true)),
                FIXED_NOW);
        ScheduleReconciliationReport negativeReport = service.reconcile(negativeLedger);
        assertThat(negativeReport.balanced()).isFalse();
        assertThat(negativeReport.diagnosticMessage()).contains("Negative");

        LoanRepaymentLedgerRecord conservationBroken = new LoanRepaymentLedgerRecord(
                tenantA,
                UUID.fromString("dddddddd-dddd-dddd-dddd-ddddddddd159"),
                "USD",
                new BigDecimal("1000.00"),
                new BigDecimal("500.00"),
                new BigDecimal("80.00"),
                BigDecimal.ZERO.setScale(2),
                new BigDecimal("400.00"),
                RepaymentScheduleStatus.ACTIVE,
                0L,
                List.of(new ScheduleInstallmentRecord(1, new BigDecimal("500.00"), new BigDecimal("80.00"),
                        BigDecimal.ZERO.setScale(2), BigDecimal.ZERO.setScale(2), false)),
                FIXED_NOW);
        ScheduleReconciliationReport conservationReport = service.reconcile(conservationBroken);
        assertThat(conservationReport.balanced()).isFalse();
        assertThat(conservationReport.driftAmount()).isEqualByComparingTo("-100.00");
        assertThat(store.listOutbox(tenantA)).isEmpty();
    }

    @Test
    void enforcesValidationCurrencyOptimisticLockingAndTenantIsolation() {
        assertThatThrownBy(() -> new RepaymentAllocationRequest(
                tenantA, loanId, "idem-zero", BigDecimal.ZERO, "USD", 0L, FIXED_NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAllocationRequest(
                tenantA, loanId, " ", new BigDecimal("10.00"), "USD", 0L, FIXED_NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAllocationRequest(
                tenantA, loanId, "idem-neg-ver", new BigDecimal("10.00"), "USD", -1L, FIXED_NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ScheduleInstallmentRecord(
                0, new BigDecimal("10.00"), new BigDecimal("1.00"),
                BigDecimal.ZERO, BigDecimal.ZERO, false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ScheduleInstallmentRecord(
                1, new BigDecimal("10.00"), new BigDecimal("1.00"),
                new BigDecimal("11.00"), BigDecimal.ZERO, false))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> service.applyRepayment(new RepaymentAllocationRequest(
                tenantA, loanId, "idem-eur", new BigDecimal("100.00"), "EUR", 0L, FIXED_NOW)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Currency");

        UUID unknownLoan = UUID.fromString("eeeeeeee-eeee-eeee-eeee-eeeeeeeee159");
        assertThatThrownBy(() -> service.applyRepayment(new RepaymentAllocationRequest(
                tenantA, unknownLoan, "idem-missing", new BigDecimal("100.00"), "USD", 0L, FIXED_NOW)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Loan not found");

        assertThatThrownBy(() -> service.applyRepayment(new RepaymentAllocationRequest(
                tenantA, loanId, "idem-stale", new BigDecimal("100.00"), "USD", 99L, FIXED_NOW)))
                .isInstanceOf(OptimisticLockingFailureException.class);

        assertThatThrownBy(() -> service.applyRepayment(new RepaymentAllocationRequest(
                tenantB, loanId, "idem-cross-tenant", new BigDecimal("100.00"), "USD", 0L, FIXED_NOW)))
                .isInstanceOf(SecurityException.class);

        LoanRepaymentReconciliationService defaultClockService = new LoanRepaymentReconciliationService(store);
        assertThat(defaultClockService.reconcile(store.findLoan(tenantA, loanId).orElseThrow()).balanced()).isTrue();
    }

    @Test
    void verifiesFlywayRlsMigrationAndGherkinChoreographyArtifacts() throws Exception {
        Path root = Path.of("").toAbsolutePath();
        if (root.endsWith("lending-runtime")) {
            root = root.getParent();
        }

        Path sqlPath = root.resolve(
                "lending-runtime/src/main/resources/db/migration/V1__lend_repayment_schedule_reconciliation_rls.sql");
        assertThat(Files.exists(sqlPath)).isTrue();
        String sql = Files.readString(sqlPath);
        assertThat(sql).contains("ENABLE ROW LEVEL SECURITY");
        assertThat(sql).contains("FORCE ROW LEVEL SECURITY");
        assertThat(sql).contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid");
        assertThat(sql).contains("CHECK (remaining_principal >= 0)");
        assertThat(sql).contains("evt.ln.loan.repayment-reconciled.v1");

        Path featurePath = root.resolve(
                "src/test/resources/features/lend/loan_repayment_schedule_reconciliation_guard.feature");
        assertThat(Files.exists(featurePath)).isTrue();
        String feature = Files.readString(featurePath);
        assertThat(feature).contains("ELMS-159");
        assertThat(feature).contains("docs/architecture/README.md");

        Path choreographyRef = root.resolve("docs/architecture/README.md");
        assertThat(Files.exists(choreographyRef)).isTrue();
    }

    private static LoanRepaymentLedgerRecord sampleActiveLoan(UUID tenantId, UUID loanId) {
        return new LoanRepaymentLedgerRecord(
                tenantId,
                loanId,
                "USD",
                new BigDecimal("1000.00"),
                new BigDecimal("1000.00"),
                new BigDecimal("80.00"),
                BigDecimal.ZERO.setScale(2),
                BigDecimal.ZERO.setScale(2),
                RepaymentScheduleStatus.ACTIVE,
                0L,
                List.of(
                        new ScheduleInstallmentRecord(
                                1,
                                new BigDecimal("500.00"),
                                new BigDecimal("50.00"),
                                BigDecimal.ZERO.setScale(2),
                                BigDecimal.ZERO.setScale(2),
                                false),
                        new ScheduleInstallmentRecord(
                                2,
                                new BigDecimal("500.00"),
                                new BigDecimal("30.00"),
                                BigDecimal.ZERO.setScale(2),
                                BigDecimal.ZERO.setScale(2),
                                false)),
                FIXED_NOW);
    }
}
