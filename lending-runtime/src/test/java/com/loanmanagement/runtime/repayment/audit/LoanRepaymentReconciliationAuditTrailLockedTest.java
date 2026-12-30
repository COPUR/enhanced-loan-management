package com.loanmanagement.runtime.repayment.audit;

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
 * Locked red-first acceptance and unit test suite for ELMS-185:
 * Loan repayment schedule reconciliation and principal-interest balance check: audit trail (follow-up 4).
 */
class LoanRepaymentReconciliationAuditTrailLockedTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T19:00:00Z"), ZoneOffset.UTC);

    private static RepaymentAuditLedgerState sampleThreeInstallmentLoan(UUID tenantId, UUID loanId) {
        List<RepaymentScheduleInstallment> installments = List.of(
                new RepaymentScheduleInstallment(1, new BigDecimal("4000.00"), new BigDecimal("300.00"),
                        new BigDecimal("0.00"), new BigDecimal("0.00")),
                new RepaymentScheduleInstallment(2, new BigDecimal("4000.00"), new BigDecimal("200.00"),
                        new BigDecimal("0.00"), new BigDecimal("0.00")),
                new RepaymentScheduleInstallment(3, new BigDecimal("4000.00"), new BigDecimal("100.00"),
                        new BigDecimal("0.00"), new BigDecimal("0.00"))
        );
        return new RepaymentAuditLedgerState(
                tenantId,
                loanId,
                "AED",
                new BigDecimal("12000.00"),
                new BigDecimal("12000.00"),
                new BigDecimal("600.00"),
                new BigDecimal("0.00"),
                new BigDecimal("0.00"),
                RepaymentLedgerStatus.ACTIVE,
                0L,
                0L,
                RepaymentAuditEntry.GENESIS_HASH,
                installments
        );
    }

    @Test
    void splitsInterestFirstThenPrincipalReconcilesBalanceAndAppendsHashChainedAuditAndOutboxAtomically() {
        InMemoryRepaymentAuditStore store = new InMemoryRepaymentAuditStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        RepaymentReconciliationAuditTrailService service =
                new RepaymentReconciliationAuditTrailService(store, FIXED_CLOCK);

        RepaymentAuditReceipt first = service.recordAndApplyRepayment(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-185-001",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-elms-185-001",
                0L
        ));

        assertThat(first.replayed()).isFalse();
        assertThat(first.tenantId()).isEqualTo(TENANT_A);
        assertThat(first.loanId()).isEqualTo(loanId);
        assertThat(first.paymentAmount()).isEqualByComparingTo("4300.00");
        assertThat(first.interestApplied()).isEqualByComparingTo("300.00");
        assertThat(first.principalApplied()).isEqualByComparingTo("4000.00");
        assertThat(first.remainingPrincipalAfter()).isEqualByComparingTo("8000.00");
        assertThat(first.remainingInterestAfter()).isEqualByComparingTo("300.00");
        assertThat(first.loanStatusAfter()).isEqualTo(RepaymentLedgerStatus.ACTIVE);
        assertThat(first.newVersion()).isEqualTo(1L);
        assertThat(first.outboxEvent().eventType()).isEqualTo(RepaymentAuditOutboxEvent.EVENT_TYPE);

        RepaymentAuditEntry entry1 = first.auditEntry();
        assertThat(entry1.sequenceNumber()).isEqualTo(1L);
        assertThat(entry1.transitionType()).isEqualTo(RepaymentAuditTransitionType.REPAYMENT_APPLIED);
        assertThat(entry1.outcome()).isEqualTo(RepaymentAuditOutcomeStatus.ACCEPTED);
        assertThat(entry1.previousHash()).isEqualTo(RepaymentAuditEntry.GENESIS_HASH);
        assertThat(entry1.entryHash()).hasSize(64);
        assertThat(entry1.actorRole()).isEqualTo("owner");
        assertThat(entry1.correlationId()).isEqualTo("corr-elms-185-001");

        // Second repayment pays off remaining 8300.00 (300.00 interest + 8000.00 principal)
        RepaymentAuditReceipt payoff = service.recordAndApplyRepayment(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-185-002",
                new BigDecimal("8300.00"),
                "AED",
                "servicing-operator",
                "corr-elms-185-002",
                1L
        ));

        assertThat(payoff.replayed()).isFalse();
        assertThat(payoff.interestApplied()).isEqualByComparingTo("300.00");
        assertThat(payoff.principalApplied()).isEqualByComparingTo("8000.00");
        assertThat(payoff.remainingPrincipalAfter()).isEqualByComparingTo("0.00");
        assertThat(payoff.remainingInterestAfter()).isEqualByComparingTo("0.00");
        assertThat(payoff.loanStatusAfter()).isEqualTo(RepaymentLedgerStatus.PAID_OFF);
        assertThat(payoff.newVersion()).isEqualTo(2L);
        assertThat(payoff.auditEntry().sequenceNumber()).isEqualTo(2L);
        assertThat(payoff.auditEntry().transitionType()).isEqualTo(RepaymentAuditTransitionType.REPAYMENT_PAID_OFF);
        assertThat(payoff.auditEntry().previousHash()).isEqualTo(entry1.entryHash());

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(2);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(2);

        RepaymentAuditVerificationReport report = service.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.scheduleBalanced()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.totalEntries()).isEqualTo(2);
        assertThat(report.originalPrincipal()).isEqualByComparingTo("12000.00");
        assertThat(report.remainingPrincipal()).isEqualByComparingTo("0.00");
        assertThat(report.auditedPrincipalPaid()).isEqualByComparingTo("12000.00");
        assertThat(report.auditedInterestPaid()).isEqualByComparingTo("600.00");
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
        assertThat(report.brokenReason()).isEmpty();
    }

    @Test
    void duplicateIdempotencyKeyReturnsOriginalReceiptAndAppendsChainedReplayAuditEntryWithoutDoubleDeduction() {
        InMemoryRepaymentAuditStore store = new InMemoryRepaymentAuditStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        RepaymentReconciliationAuditTrailService service =
                new RepaymentReconciliationAuditTrailService(store, FIXED_CLOCK);

        RepaymentAuditRequest request = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-185-replay",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-elms-185-replay",
                0L
        );

        RepaymentAuditReceipt first = service.recordAndApplyRepayment(request);
        RepaymentAuditReceipt replay = service.recordAndApplyRepayment(request);

        assertThat(first.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.repaymentId()).isEqualTo(first.repaymentId());
        assertThat(replay.principalApplied()).isEqualByComparingTo("4000.00");
        assertThat(replay.interestApplied()).isEqualByComparingTo("300.00");
        assertThat(replay.remainingPrincipalAfter()).isEqualByComparingTo("8000.00");
        assertThat(replay.auditEntry().sequenceNumber()).isEqualTo(2L);
        assertThat(replay.auditEntry().transitionType()).isEqualTo(RepaymentAuditTransitionType.REPAYMENT_REPLAYED);
        assertThat(replay.auditEntry().outcome()).isEqualTo(RepaymentAuditOutcomeStatus.REPLAYED);
        assertThat(replay.auditEntry().previousHash()).isEqualTo(first.auditEntry().entryHash());

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(2);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(2);

        RepaymentAuditVerificationReport report = service.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.scheduleBalanced()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.auditedPrincipalPaid()).isEqualByComparingTo("4000.00");
        assertThat(report.auditedInterestPaid()).isEqualByComparingTo("300.00");
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
    }

    @Test
    void rejectsOverpaymentAndPreExistingBalanceDriftFailClosedWithoutMutatingLedgerOrAudit() {
        InMemoryRepaymentAuditStore store = new InMemoryRepaymentAuditStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        RepaymentReconciliationAuditTrailService service =
                new RepaymentReconciliationAuditTrailService(store, FIXED_CLOCK);

        // Overpayment exceeding total remaining payoff (12600.00)
        assertThatThrownBy(() -> service.recordAndApplyRepayment(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-185-overpay",
                new BigDecimal("12600.01"),
                "AED",
                "owner",
                "corr-overpay",
                0L
        )))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("OVERPAYMENT_EXCEEDS_PAYOFF");

        assertThat(store.findAuditTrail(TENANT_A, loanId)).isEmpty();
        assertThat(store.findOutboxEvents(TENANT_A)).isEmpty();
        assertThat(store.findLoan(TENANT_A, loanId).orElseThrow().remainingPrincipal())
                .isEqualByComparingTo("12000.00");

        // Pre-existing drifted ledger (remainingPrincipal does not match sum of schedule remaining principal)
        UUID driftedLoanId = UUID.randomUUID();
        List<RepaymentScheduleInstallment> driftedInstallments = List.of(
                new RepaymentScheduleInstallment(1, new BigDecimal("5000.00"), new BigDecimal("250.00"),
                        new BigDecimal("0.00"), new BigDecimal("0.00"))
        );
        store.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A,
                driftedLoanId,
                "AED",
                new BigDecimal("5000.00"),
                new BigDecimal("4900.00"),
                new BigDecimal("250.00"),
                new BigDecimal("0.00"),
                new BigDecimal("0.00"),
                RepaymentLedgerStatus.ACTIVE,
                0L,
                0L,
                RepaymentAuditEntry.GENESIS_HASH,
                driftedInstallments
        ));

        assertThatThrownBy(() -> service.recordAndApplyRepayment(new RepaymentAuditRequest(
                TENANT_A,
                driftedLoanId,
                "idem-elms-185-drift",
                new BigDecimal("500.00"),
                "AED",
                "owner",
                "corr-drift",
                0L
        )))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("PRE_REPAYMENT_BALANCE_DRIFT");

        assertThat(store.findAuditTrail(TENANT_A, driftedLoanId)).isEmpty();
        assertThat(store.findOutboxEvents(TENANT_A)).isEmpty();
    }

    @Test
    void rejectsIdempotencyConflictStaleVersionCurrencyMismatchAndCrossTenantAccessFailClosed() {
        InMemoryRepaymentAuditStore store = new InMemoryRepaymentAuditStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        RepaymentReconciliationAuditTrailService service =
                new RepaymentReconciliationAuditTrailService(store, FIXED_CLOCK);

        // Malformed request guards
        assertThatThrownBy(() -> new RepaymentAuditRequest(
                TENANT_A, loanId, " ", new BigDecimal("100.00"), "AED", "owner", "corr", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-zero", BigDecimal.ZERO, "AED", "owner", "corr", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-neg", new BigDecimal("-10.00"), "AED", "owner", "corr", 0L))
                .isInstanceOf(IllegalArgumentException.class);

        // Currency mismatch
        assertThatThrownBy(() -> service.recordAndApplyRepayment(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-usd", new BigDecimal("1000.00"), "USD", "owner", "corr", 0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("currency");

        // Stale optimistic lock version
        assertThatThrownBy(() -> service.recordAndApplyRepayment(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-stale", new BigDecimal("1000.00"), "AED", "owner", "corr", 5L)))
                .isInstanceOf(OptimisticLockingFailureException.class);

        // Cross-tenant isolation
        assertThatThrownBy(() -> service.recordAndApplyRepayment(new RepaymentAuditRequest(
                TENANT_B, loanId, "idem-xtenant", new BigDecimal("1000.00"), "AED", "owner", "corr", 0L)))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("tenant");
        assertThatThrownBy(() -> service.verifyAuditTrailAndReconcile(TENANT_B, loanId))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("tenant");

        // Idempotency payload conflict
        service.recordAndApplyRepayment(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-conflict-185", new BigDecimal("1000.00"), "AED", "owner", "corr-1", 0L));
        assertThatThrownBy(() -> service.recordAndApplyRepayment(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-conflict-185", new BigDecimal("1500.00"), "AED", "owner", "corr-2", 0L)))
                .isInstanceOf(RepaymentAuditConflictException.class)
                .hasMessageContaining("idem-conflict-185");

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);
        assertThat(store.findOutboxEvents(TENANT_B)).isEmpty();
    }

    @Test
    void detectsTamperedAuditEntryHashInChainVerification() {
        InMemoryRepaymentAuditStore store = new InMemoryRepaymentAuditStore();
        UUID loanId = UUID.randomUUID();
        List<RepaymentScheduleInstallment> installments = List.of(
                new RepaymentScheduleInstallment(1, new BigDecimal("5000.00"), new BigDecimal("250.00"),
                        new BigDecimal("1000.00"), new BigDecimal("250.00"))
        );
        store.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A,
                loanId,
                "AED",
                new BigDecimal("5000.00"),
                new BigDecimal("4000.00"),
                new BigDecimal("250.00"),
                new BigDecimal("1000.00"),
                new BigDecimal("250.00"),
                RepaymentLedgerStatus.ACTIVE,
                1L,
                1L,
                "0".repeat(64),
                installments
        ));
        store.seedAuditEntry(new RepaymentAuditEntry(
                UUID.randomUUID(),
                TENANT_A,
                loanId,
                1L,
                RepaymentAuditTransitionType.REPAYMENT_APPLIED,
                RepaymentAuditOutcomeStatus.ACCEPTED,
                "idem-tampered-185",
                "a".repeat(64),
                new BigDecimal("1250.00"),
                new BigDecimal("1000.00"),
                new BigDecimal("250.00"),
                new BigDecimal("4000.00"),
                new BigDecimal("0.00"),
                "AED",
                "owner",
                "corr-tampered",
                RepaymentAuditEntry.GENESIS_HASH,
                "0".repeat(64),
                Instant.now(FIXED_CLOCK)
        ));

        RepaymentReconciliationAuditTrailService service =
                new RepaymentReconciliationAuditTrailService(store, FIXED_CLOCK);
        RepaymentAuditVerificationReport report = service.verifyAuditTrailAndReconcile(TENANT_A, loanId);

        assertThat(report.chainIntact()).isFalse();
        assertThat(report.reconciled()).isFalse();
        assertThat(report.brokenReason()).contains("hash mismatch");
    }

    @Test
    void flywayAuditMigrationGherkinAndChoreographyRefAreCompliant() throws IOException {
        Path migration = Path.of("lending-runtime/src/main/resources/db/migration/V185__lend_repayment_reconciliation_audit_trail_rls.sql");
        if (!Files.exists(migration)) {
            migration = Path.of("src/main/resources/db/migration/V185__lend_repayment_reconciliation_audit_trail_rls.sql");
        }
        assertThat(migration).exists();
        String sql = Files.readString(migration);
        assertThat(sql).contains("PRIMARY KEY (tenant_id, id)");
        assertThat(sql).contains("UNIQUE (tenant_id, idempotency_key)");
        assertThat(sql).contains("UNIQUE (tenant_id, loan_id, sequence_number)");
        assertThat(sql).contains("ENABLE ROW LEVEL SECURITY");
        assertThat(sql).contains("FORCE ROW LEVEL SECURITY");
        assertThat(sql).contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid");
        assertThat(sql).contains("evt.ln.loan.repayment-reconciliation-audit-recorded.v1");

        Path feature = Path.of("src/test/resources/features/lend/loan_repayment_schedule_reconciliation_guard_followup_4.feature");
        if (!Files.exists(feature)) {
            feature = Path.of("../src/test/resources/features/lend/loan_repayment_schedule_reconciliation_guard_followup_4.feature");
        }
        assertThat(feature).exists();
        assertThat(Files.readString(feature)).contains("@ELMS-185");

        Path choreography = Path.of("docs/architecture/README.md");
        if (!Files.exists(choreography)) {
            choreography = Path.of("../docs/architecture/README.md");
        }
        assertThat(choreography).exists();
    }
}
