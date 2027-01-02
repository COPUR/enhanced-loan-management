package com.loanmanagement.runtime.repayment.audittrail;

import com.loanmanagement.runtime.repayment.audit.InMemoryRepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditConflictException;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditEntry;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;
import com.loanmanagement.runtime.repayment.audit.RepaymentBalanceDriftException;
import com.loanmanagement.runtime.repayment.audit.RepaymentLedgerStatus;
import com.loanmanagement.runtime.repayment.audit.RepaymentReconciliationAuditTrailService;
import com.loanmanagement.runtime.repayment.audit.RepaymentScheduleInstallment;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Locked red-first acceptance and unit test suite for ELMS-200:
 * Loan repayment schedule reconciliation and principal-interest balance check: audit trail (follow-up 16).
 */
class LoanRepaymentReconciliationAuditTrailGuardLockedTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Instant BASE_TIME = Instant.parse("2027-01-02T09:00:00Z");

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

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        private MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    @Test
    void recordsBeforeAfterPrincipalInterestSnapshotsPayoffTransitionHashChainAndOutboxAtomically() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentAuditTrailStore trailStore = new InMemoryRepaymentAuditTrailStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, clock);
        RepaymentReconciliationAuditTrailGuardService service = new RepaymentReconciliationAuditTrailGuardService(
                auditService, auditStore, trailStore, RepaymentAuditTrailPolicy.defaults(), clock
        );

        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        RepaymentAuditTrailOutcome first = service.executeAndRecordAuditTrail(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-200-001",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-elms-200-001",
                0L
        ));

        assertThat(first.replayed()).isFalse();
        assertThat(first.repaymentReceipt().interestApplied()).isEqualByComparingTo("300.00");
        assertThat(first.repaymentReceipt().principalApplied()).isEqualByComparingTo("4000.00");
        assertThat(first.repaymentReceipt().loanStatusAfter()).isEqualTo(RepaymentLedgerStatus.ACTIVE);
        assertThat(first.outboxEvent().eventType()).isEqualTo(RepaymentAuditTrailOutboxEvent.EVENT_TYPE);

        RepaymentAuditTrailRecord rec1 = first.trailRecord();
        assertThat(rec1.trailSequence()).isEqualTo(1L);
        assertThat(rec1.transitionType()).isEqualTo(RepaymentAuditTrailTransitionType.REPAYMENT_ALLOCATED);
        assertThat(rec1.remainingPrincipalBefore()).isEqualByComparingTo("12000.00");
        assertThat(rec1.remainingPrincipalAfter()).isEqualByComparingTo("8000.00");
        assertThat(rec1.remainingInterestBefore()).isEqualByComparingTo("600.00");
        assertThat(rec1.remainingInterestAfter()).isEqualByComparingTo("300.00");
        assertThat(rec1.ledgerVersionBefore()).isEqualTo(0L);
        assertThat(rec1.ledgerVersionAfter()).isEqualTo(1L);
        assertThat(rec1.scheduleDigestBefore()).hasSize(64);
        assertThat(rec1.scheduleDigestAfter()).hasSize(64);
        assertThat(rec1.scheduleDigestAfter()).isNotEqualTo(rec1.scheduleDigestBefore());
        assertThat(rec1.previousHash()).isEqualTo(RepaymentAuditTrailRecord.GENESIS_HASH);
        assertThat(rec1.recordHash()).hasSize(64);

        clock.advance(Duration.ofMinutes(10));

        RepaymentAuditTrailOutcome payoff = service.executeAndRecordAuditTrail(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-200-002",
                new BigDecimal("8300.00"),
                "AED",
                "servicing-operator",
                "corr-elms-200-002",
                1L
        ));

        assertThat(payoff.replayed()).isFalse();
        assertThat(payoff.repaymentReceipt().loanStatusAfter()).isEqualTo(RepaymentLedgerStatus.PAID_OFF);
        RepaymentAuditTrailRecord rec2 = payoff.trailRecord();
        assertThat(rec2.trailSequence()).isEqualTo(2L);
        assertThat(rec2.transitionType()).isEqualTo(RepaymentAuditTrailTransitionType.REPAYMENT_PAYOFF_SETTLED);
        assertThat(rec2.remainingPrincipalBefore()).isEqualByComparingTo("8000.00");
        assertThat(rec2.remainingPrincipalAfter()).isEqualByComparingTo("0.00");
        assertThat(rec2.remainingInterestBefore()).isEqualByComparingTo("300.00");
        assertThat(rec2.remainingInterestAfter()).isEqualByComparingTo("0.00");
        assertThat(rec2.scheduleDigestBefore()).isEqualTo(rec1.scheduleDigestAfter());
        assertThat(rec2.previousHash()).isEqualTo(rec1.recordHash());

        assertThat(trailStore.findTrailRecords(TENANT_A, loanId)).hasSize(2);
        assertThat(trailStore.findOutboxEvents(TENANT_A)).hasSize(2);

        RepaymentAuditTrailVerificationReport report = service.verifyComplianceAuditTrail(TENANT_A, loanId);
        assertThat(report.fullyVerified()).isTrue();
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.snapshotContinuityIntact()).isTrue();
        assertThat(report.checkpointsIntact()).isTrue();
        assertThat(report.scheduleBalanced()).isTrue();
        assertThat(report.ledgerReconciled()).isTrue();
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
        assertThat(report.totalRecords()).isEqualTo(2);
        assertThat(report.failureReason()).isEmpty();
    }

    @Test
    void attestsIdempotentReplayWithZeroPrincipalInterestDeltaAndRejectsConflictingReuseFailClosed() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentAuditTrailStore trailStore = new InMemoryRepaymentAuditTrailStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, clock);
        RepaymentReconciliationAuditTrailGuardService service = new RepaymentReconciliationAuditTrailGuardService(
                auditService, auditStore, trailStore, RepaymentAuditTrailPolicy.defaults(), clock
        );

        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        RepaymentAuditRequest initial = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-200-replay",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-elms-200-replay-1",
                0L
        );
        RepaymentAuditTrailOutcome first = service.executeAndRecordAuditTrail(initial);

        clock.advance(Duration.ofSeconds(30));

        RepaymentAuditRequest retry = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-200-replay",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-elms-200-replay-2",
                0L
        );
        RepaymentAuditTrailOutcome replay = service.executeAndRecordAuditTrail(retry);

        assertThat(replay.replayed()).isTrue();
        assertThat(replay.repaymentReceipt().repaymentId()).isEqualTo(first.repaymentReceipt().repaymentId());
        assertThat(replay.trailRecord().trailSequence()).isEqualTo(2L);
        assertThat(replay.trailRecord().transitionType())
                .isEqualTo(RepaymentAuditTrailTransitionType.REPAYMENT_REPLAY_ATTESTED);
        assertThat(replay.trailRecord().principalApplied()).isEqualByComparingTo("0.00");
        assertThat(replay.trailRecord().interestApplied()).isEqualByComparingTo("0.00");
        assertThat(replay.trailRecord().remainingPrincipalBefore()).isEqualByComparingTo("8000.00");
        assertThat(replay.trailRecord().remainingPrincipalAfter()).isEqualByComparingTo("8000.00");
        assertThat(replay.trailRecord().scheduleDigestBefore())
                .isEqualTo(replay.trailRecord().scheduleDigestAfter());
        assertThat(replay.trailRecord().previousHash()).isEqualTo(first.trailRecord().recordHash());

        // Conflicting payload reuse with same idempotency key must fail closed with zero additional trail records
        RepaymentAuditRequest conflicting = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-200-replay",
                new BigDecimal("4350.00"),
                "AED",
                "owner",
                "corr-elms-200-conflict",
                1L
        );
        assertThatThrownBy(() -> service.executeAndRecordAuditTrail(conflicting))
                .isInstanceOf(RepaymentAuditConflictException.class)
                .hasMessageContaining("idem-elms-200-replay");

        assertThat(trailStore.findTrailRecords(TENANT_A, loanId)).hasSize(2);
        RepaymentAuditTrailVerificationReport report = service.verifyComplianceAuditTrail(TENANT_A, loanId);
        assertThat(report.fullyVerified()).isTrue();
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
    }

    @Test
    void rejectsOverpaymentPreExistingDriftAndPaidOffLoanFailClosedWithZeroStateMutation() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentAuditTrailStore trailStore = new InMemoryRepaymentAuditTrailStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, clock);
        RepaymentReconciliationAuditTrailGuardService service = new RepaymentReconciliationAuditTrailGuardService(
                auditService, auditStore, trailStore, RepaymentAuditTrailPolicy.defaults(), clock
        );

        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        service.executeAndRecordAuditTrail(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-200-base",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-base",
                0L
        ));

        // 1. Overpayment exceeding remaining payoff (8300.00) must fail closed without mutating ledger or trail
        RepaymentAuditRequest overpay = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-200-overpay",
                new BigDecimal("8300.01"),
                "AED",
                "owner",
                "corr-overpay",
                1L
        );
        assertThatThrownBy(() -> service.executeAndRecordAuditTrail(overpay))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("OVERPAYMENT_EXCEEDS_PAYOFF");

        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(trailStore.findTrailRecords(TENANT_A, loanId)).hasSize(1);
        assertThat(trailStore.findOutboxEvents(TENANT_A)).hasSize(1);

        // 2. Pre-existing ledger balance drift must fail closed before applying repayment
        UUID driftedLoanId = UUID.randomUUID();
        List<RepaymentScheduleInstallment> driftedInstallments = List.of(
                new RepaymentScheduleInstallment(1, new BigDecimal("5000.00"), new BigDecimal("200.00"),
                        new BigDecimal("0.00"), new BigDecimal("0.00"))
        );
        auditStore.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A,
                driftedLoanId,
                "AED",
                new BigDecimal("5000.00"),
                new BigDecimal("4900.00"),
                new BigDecimal("200.00"),
                new BigDecimal("0.00"),
                new BigDecimal("0.00"),
                RepaymentLedgerStatus.ACTIVE,
                0L,
                0L,
                RepaymentAuditEntry.GENESIS_HASH,
                driftedInstallments
        ));

        RepaymentAuditRequest driftedReq = new RepaymentAuditRequest(
                TENANT_A,
                driftedLoanId,
                "idem-elms-200-drift",
                new BigDecimal("500.00"),
                "AED",
                "owner",
                "corr-drift",
                0L
        );
        assertThatThrownBy(() -> service.executeAndRecordAuditTrail(driftedReq))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("PRE_REPAYMENT_BALANCE_DRIFT");
        assertThat(trailStore.findTrailRecords(TENANT_A, driftedLoanId)).isEmpty();

        // 3. Paying off the valid loan and attempting another payment fails closed with LOAN_ALREADY_PAID_OFF
        service.executeAndRecordAuditTrail(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-200-settle",
                new BigDecimal("8300.00"),
                "AED",
                "owner",
                "corr-settle",
                1L
        ));
        RepaymentAuditRequest afterPaidOff = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-200-after-payoff",
                new BigDecimal("10.00"),
                "AED",
                "owner",
                "corr-after-payoff",
                2L
        );
        assertThatThrownBy(() -> service.executeAndRecordAuditTrail(afterPaidOff))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("LOAN_ALREADY_PAID_OFF");

        assertThat(trailStore.findTrailRecords(TENANT_A, loanId)).hasSize(2);
        assertThat(service.verifyComplianceAuditTrail(TENANT_A, loanId).fullyVerified()).isTrue();
    }

    @Test
    void sealsCryptographicCheckpointsWithRetentionLockAndDetectsRecordOrCheckpointTampering() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentAuditTrailStore trailStore = new InMemoryRepaymentAuditTrailStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, clock);
        RepaymentReconciliationAuditTrailGuardService service = new RepaymentReconciliationAuditTrailGuardService(
                auditService, auditStore, trailStore, RepaymentAuditTrailPolicy.defaults(), clock
        );

        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        // Cannot seal before any transitions exist
        assertThatThrownBy(() -> service.sealAuditCheckpoint(TENANT_A, loanId, "compliance-auditor", "corr-empty"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No unsealed");

        service.executeAndRecordAuditTrail(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-elms-200-cp-1", new BigDecimal("4300.00"),
                "AED", "owner", "corr-cp-1", 0L
        ));
        clock.advance(Duration.ofHours(1));

        RepaymentAuditCheckpoint cp1 = service.sealAuditCheckpoint(
                TENANT_A, loanId, "compliance-auditor", "corr-seal-1"
        );
        assertThat(cp1.checkpointNumber()).isEqualTo(1L);
        assertThat(cp1.fromSequence()).isEqualTo(1L);
        assertThat(cp1.toSequence()).isEqualTo(1L);
        assertThat(cp1.checkpointRootHash()).hasSize(64);
        assertThat(cp1.cumulativePrincipalPaid()).isEqualByComparingTo("4000.00");
        assertThat(cp1.cumulativeInterestPaid()).isEqualByComparingTo("300.00");
        assertThat(cp1.remainingPrincipal()).isEqualByComparingTo("8000.00");
        assertThat(cp1.remainingInterest()).isEqualByComparingTo("300.00");
        assertThat(cp1.retentionLockedUntil()).isEqualTo(cp1.sealedAt().plus(Duration.ofDays(2555)));

        // Sealing again with no new transitions fails closed
        assertThatThrownBy(() -> service.sealAuditCheckpoint(TENANT_A, loanId, "compliance-auditor", "corr-dup-seal"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No unsealed");

        // Second repayment + second checkpoint
        clock.advance(Duration.ofHours(2));
        service.executeAndRecordAuditTrail(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-elms-200-cp-2", new BigDecimal("8300.00"),
                "AED", "servicing-operator", "corr-cp-2", 1L
        ));
        RepaymentAuditCheckpoint cp2 = service.sealAuditCheckpoint(
                TENANT_A, loanId, "compliance-auditor", "corr-seal-2"
        );
        assertThat(cp2.checkpointNumber()).isEqualTo(2L);
        assertThat(cp2.fromSequence()).isEqualTo(2L);
        assertThat(cp2.toSequence()).isEqualTo(3L);
        assertThat(cp2.remainingPrincipal()).isEqualByComparingTo("0.00");

        RepaymentAuditTrailVerificationReport cleanReport = service.verifyComplianceAuditTrail(TENANT_A, loanId);
        assertThat(cleanReport.fullyVerified()).isTrue();
        assertThat(cleanReport.totalRecords()).isEqualTo(4);
        assertThat(cleanReport.totalCheckpoints()).isEqualTo(2);
        assertThat(cleanReport.sealedUpToSequence()).isEqualTo(3L);

        // Tampering with a sealed record breaks chain verification immediately
        RepaymentAuditTrailRecord original = trailStore.findTrailRecords(TENANT_A, loanId).get(0);
        RepaymentAuditTrailRecord tampered = new RepaymentAuditTrailRecord(
                original.recordId(),
                original.tenantId(),
                original.loanId(),
                original.trailSequence(),
                original.transitionType(),
                original.idempotencyKey(),
                original.payloadFingerprint(),
                original.paymentAmount(),
                original.principalApplied(),
                original.interestApplied(),
                original.remainingPrincipalBefore(),
                original.remainingPrincipalAfter(),
                original.remainingInterestBefore(),
                original.remainingInterestAfter(),
                original.scheduleDigestBefore(),
                original.scheduleDigestAfter(),
                original.ledgerVersionBefore(),
                original.ledgerVersionAfter(),
                original.currency(),
                original.actorRole(),
                "TAMPERED-CORRELATION",
                original.previousHash(),
                original.recordHash(),
                original.recordedAt()
        );
        trailStore.replaceRecordForTamperTest(TENANT_A, loanId, 0, tampered);

        RepaymentAuditTrailVerificationReport tamperedReport = service.verifyComplianceAuditTrail(TENANT_A, loanId);
        assertThat(tamperedReport.fullyVerified()).isFalse();
        assertThat(tamperedReport.chainIntact()).isFalse();
        assertThat(tamperedReport.failureReason()).contains("hash mismatch");
    }

    @Test
    void enforcesOptimisticLockingCrossTenantIsolationDisallowedActorRoleAndCurrencyMatchFailClosed() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentAuditTrailStore trailStore = new InMemoryRepaymentAuditTrailStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, clock);
        RepaymentReconciliationAuditTrailGuardService service = new RepaymentReconciliationAuditTrailGuardService(
                auditService, auditStore, trailStore, RepaymentAuditTrailPolicy.defaults(), clock
        );

        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        // 1. Stale optimistic lock version fails closed
        RepaymentAuditRequest staleVersion = new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-elms-200-stale", new BigDecimal("4300.00"),
                "AED", "owner", "corr-stale", 5L
        );
        assertThatThrownBy(() -> service.executeAndRecordAuditTrail(staleVersion))
                .isInstanceOf(OptimisticLockingFailureException.class);

        // 2. Disallowed actor role fails closed
        RepaymentAuditRequest unauthorizedRole = new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-elms-200-role", new BigDecimal("4300.00"),
                "AED", "untrusted-external-guest", "corr-role", 0L
        );
        assertThatThrownBy(() -> service.executeAndRecordAuditTrail(unauthorizedRole))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Actor role not permitted");

        // 3. Currency mismatch fails closed
        RepaymentAuditRequest wrongCurrency = new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-elms-200-ccy", new BigDecimal("4300.00"),
                "USD", "owner", "corr-ccy", 0L
        );
        assertThatThrownBy(() -> service.executeAndRecordAuditTrail(wrongCurrency))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("currency");

        assertThat(trailStore.findTrailRecords(TENANT_A, loanId)).isEmpty();
        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).isEmpty();

        // Execute valid repayment under TENANT_A
        service.executeAndRecordAuditTrail(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-elms-200-valid", new BigDecimal("4300.00"),
                "AED", "owner", "corr-valid", 0L
        ));

        // 4. Cross-tenant execution, checkpoint sealing, and verification all fail closed with SecurityException
        RepaymentAuditRequest crossTenant = new RepaymentAuditRequest(
                TENANT_B, loanId, "idem-elms-200-cross", new BigDecimal("4200.00"),
                "AED", "owner", "corr-cross", 1L
        );
        assertThatThrownBy(() -> service.executeAndRecordAuditTrail(crossTenant))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.sealAuditCheckpoint(TENANT_B, loanId, "compliance-auditor", "corr-x-seal"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.verifyComplianceAuditTrail(TENANT_B, loanId))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.findAuditTrail(TENANT_B, loanId))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void enforcesGherkinTraceabilityAndV200PostgresForceRlsMigrationContract() throws IOException {
        Path featurePath = resolveRepoPath(
                "src/test/resources/features/lend/loan_repayment_schedule_reconciliation_guard_followup_16.feature"
        );
        assertThat(featurePath).exists();
        String feature = Files.readString(featurePath);
        assertThat(feature).contains("@lend @mvp @mvp4 @mvp-v0.4 @UC-LN-01 @p0 @regression");
        assertThat(feature).contains("ELMS-200");
        assertThat(feature).contains("LEND-FS-01");
        assertThat(feature).contains("LEND-F08");
        assertThat(feature).contains("docs/architecture/README.md");

        Path migrationPath = resolveRepoPath(
                "lending-runtime/src/main/resources/db/migration/"
                        + "V200__lend_repayment_reconciliation_audit_trail_guard_rls.sql"
        );
        assertThat(migrationPath).exists();
        String sql = Files.readString(migrationPath);
        assertThat(sql).contains("loan_repayment_audit_trail_records");
        assertThat(sql).contains("loan_repayment_audit_trail_checkpoints");
        assertThat(sql).contains("loan_repayment_audit_trail_outbox");
        assertThat(sql).contains("UNIQUE (tenant_id, loan_id, trail_sequence)");
        assertThat(sql).contains("UNIQUE (tenant_id, loan_id, checkpoint_number)");
        assertThat(sql).contains("trg_repayment_audit_trail_records_append_only");
        assertThat(sql).contains("trg_repayment_audit_trail_checkpoints_append_only");
        assertThat(sql).contains("FORCE ROW LEVEL SECURITY");
        assertThat(sql).contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid");
    }

    private static Path resolveRepoPath(String rel) {
        for (Path root : List.of(Path.of("."), Path.of(".."), Path.of("../.."))) {
            Path candidate = root.resolve(rel).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        return Path.of(rel);
    }
}
