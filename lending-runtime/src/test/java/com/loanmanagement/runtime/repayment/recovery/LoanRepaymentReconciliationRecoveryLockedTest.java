package com.loanmanagement.runtime.repayment.recovery;

import com.loanmanagement.runtime.repayment.audit.InMemoryRepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditConflictException;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditEntry;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditVerificationReport;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Locked red-first acceptance and unit test suite for ELMS-191:
 * Loan repayment schedule reconciliation and principal-interest balance check: recovery (follow-up 10).
 */
class LoanRepaymentReconciliationRecoveryLockedTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Instant BASE_TIME = Instant.parse("2026-12-30T20:00:00Z");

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
    void recoversFromTransientDownstreamFailuresAppliesInterestFirstReconcilesBalanceAndReplaysIdempotently() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentRecoveryStore recoveryStore = new InMemoryRepaymentRecoveryStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, clock);
        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        AtomicInteger gatewayCalls = new AtomicInteger(0);
        RepaymentDownstreamGateway flakyGateway = (req, attempt) -> {
            int call = gatewayCalls.incrementAndGet();
            if (call <= 2) {
                throw new TransientDownstreamException("DOWNSTREAM_503", "Clearing partner unavailable on attempt " + call);
            }
            return "dn-sync-ref-001";
        };

        RepaymentRecoveryPolicy policy = new RepaymentRecoveryPolicy(
                3, Duration.ofMillis(100), Duration.ofMillis(1000), 3, Duration.ofSeconds(30)
        );
        RepaymentReconciliationRecoveryService service = new RepaymentReconciliationRecoveryService(
                auditService, auditStore, recoveryStore, flakyGateway, policy, clock
        );

        RepaymentAuditRequest request = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-191-recover-001",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-elms-191-001",
                0L
        );

        RepaymentRecoveryOutcome outcome = service.executeWithRecovery(request);

        assertThat(gatewayCalls.get()).isEqualTo(3);
        assertThat(outcome.status()).isEqualTo(RepaymentRecoveryStatus.RECOVERED);
        assertThat(outcome.attemptsUsed()).isEqualTo(3);
        assertThat(outcome.replayed()).isFalse();
        assertThat(outcome.downstreamReference()).isEqualTo("dn-sync-ref-001");
        assertThat(outcome.deadLetterRecord()).isNull();
        assertThat(outcome.outboxEvent().eventType()).isEqualTo(RepaymentRecoveryOutboxEvent.EVENT_TYPE);
        assertThat(service.currentCircuitState(TENANT_A)).isEqualTo(CircuitBreakerState.CLOSED);

        assertThat(outcome.repaymentReceipt()).isNotNull();
        assertThat(outcome.repaymentReceipt().interestApplied()).isEqualByComparingTo("300.00");
        assertThat(outcome.repaymentReceipt().principalApplied()).isEqualByComparingTo("4000.00");
        assertThat(outcome.repaymentReceipt().remainingPrincipalAfter()).isEqualByComparingTo("8000.00");
        assertThat(outcome.repaymentReceipt().remainingInterestAfter()).isEqualByComparingTo("300.00");
        assertThat(outcome.repaymentReceipt().loanStatusAfter()).isEqualTo(RepaymentLedgerStatus.ACTIVE);

        assertThat(outcome.attempts()).hasSize(3);
        assertThat(outcome.attempts().get(0).outcome()).isEqualTo(RepaymentRecoveryAttemptOutcome.TRANSIENT_FAILURE);
        assertThat(outcome.attempts().get(0).backoffMillis()).isEqualTo(100L);
        assertThat(outcome.attempts().get(0).previousHash()).isEqualTo(RepaymentRecoveryAttempt.GENESIS_HASH);
        assertThat(outcome.attempts().get(1).outcome()).isEqualTo(RepaymentRecoveryAttemptOutcome.TRANSIENT_FAILURE);
        assertThat(outcome.attempts().get(1).backoffMillis()).isEqualTo(200L);
        assertThat(outcome.attempts().get(1).previousHash()).isEqualTo(outcome.attempts().get(0).entryHash());
        assertThat(outcome.attempts().get(2).outcome()).isEqualTo(RepaymentRecoveryAttemptOutcome.SUCCEEDED);
        assertThat(outcome.attempts().get(2).backoffMillis()).isEqualTo(0L);
        assertThat(outcome.attempts().get(2).previousHash()).isEqualTo(outcome.attempts().get(1).entryHash());

        // Idempotent replay must return the original recovered outcome with zero extra downstream calls
        RepaymentRecoveryOutcome replay = service.executeWithRecovery(request);
        assertThat(gatewayCalls.get()).isEqualTo(3);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.recoveryId()).isEqualTo(outcome.recoveryId());
        assertThat(replay.status()).isEqualTo(RepaymentRecoveryStatus.RECOVERED);
        assertThat(replay.downstreamReference()).isEqualTo("dn-sync-ref-001");
        assertThat(replay.repaymentReceipt().repaymentId()).isEqualTo(outcome.repaymentReceipt().repaymentId());

        RepaymentAuditVerificationReport ledgerReport = auditService.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(ledgerReport.chainIntact()).isTrue();
        assertThat(ledgerReport.scheduleBalanced()).isTrue();
        assertThat(ledgerReport.reconciled()).isTrue();
        assertThat(ledgerReport.auditedPrincipalPaid()).isEqualByComparingTo("4000.00");
        assertThat(ledgerReport.auditedInterestPaid()).isEqualByComparingTo("300.00");
        assertThat(ledgerReport.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(ledgerReport.interestVariance()).isEqualByComparingTo("0.00");

        RepaymentRecoveryVerificationReport recoveryReport =
                service.verifyRecoveryAuditTrail(TENANT_A, outcome.recoveryId());
        assertThat(recoveryReport.attemptChainIntact()).isTrue();
        assertThat(recoveryReport.ledgerReconciled()).isTrue();
        assertThat(recoveryReport.totalAttempts()).isEqualTo(3);
        assertThat(recoveryReport.status()).isEqualTo(RepaymentRecoveryStatus.RECOVERED);
        assertThat(recoveryReport.brokenReason()).isEmpty();
    }

    @Test
    void opensCircuitBreakerOnRepeatedTransientFailuresQuarantinesToDeadLetterAndRecoversViaHalfOpenReplay() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentRecoveryStore recoveryStore = new InMemoryRepaymentRecoveryStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, clock);
        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        AtomicInteger gatewayCalls = new AtomicInteger(0);
        AtomicReference<Boolean> downstreamHealthy = new AtomicReference<>(false);
        RepaymentDownstreamGateway controllableGateway = (req, attempt) -> {
            gatewayCalls.incrementAndGet();
            if (!downstreamHealthy.get()) {
                throw new TransientDownstreamException("DOWNSTREAM_TIMEOUT", "Partner clearing timeout");
            }
            return "dn-recovered-half-open-001";
        };

        RepaymentRecoveryPolicy policy = new RepaymentRecoveryPolicy(
                3, Duration.ofMillis(50), Duration.ofMillis(200), 3, Duration.ofSeconds(30)
        );
        RepaymentReconciliationRecoveryService service = new RepaymentReconciliationRecoveryService(
                auditService, auditStore, recoveryStore, controllableGateway, policy, clock
        );

        RepaymentAuditRequest firstRequest = new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-elms-191-dlq-001", new BigDecimal("4300.00"),
                "AED", "owner", "corr-dlq-1", 0L
        );

        RepaymentRecoveryOutcome exhausted = service.executeWithRecovery(firstRequest);
        assertThat(gatewayCalls.get()).isEqualTo(3);
        assertThat(exhausted.status()).isEqualTo(RepaymentRecoveryStatus.DEAD_LETTERED);
        assertThat(exhausted.repaymentReceipt()).isNull();
        assertThat(exhausted.deadLetterRecord()).isNotNull();
        assertThat(exhausted.deadLetterRecord().status()).isEqualTo(RepaymentRecoveryStatus.DEAD_LETTERED);
        assertThat(exhausted.deadLetterRecord().lastErrorCode()).isEqualTo("DOWNSTREAM_TIMEOUT");
        assertThat(service.currentCircuitState(TENANT_A)).isEqualTo(CircuitBreakerState.OPEN);

        // Zero ledger mutation while quarantined
        assertThat(auditStore.findLoan(TENANT_A, loanId).orElseThrow().remainingPrincipal())
                .isEqualByComparingTo("12000.00");
        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).isEmpty();

        // While circuit is OPEN, another request rejects fast without calling downstream
        RepaymentAuditRequest secondRequest = new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-elms-191-cb-open-002", new BigDecimal("4300.00"),
                "AED", "owner", "corr-cb-open", 0L
        );
        RepaymentRecoveryOutcome fastRejected = service.executeWithRecovery(secondRequest);
        assertThat(gatewayCalls.get()).isEqualTo(3);
        assertThat(fastRejected.status()).isEqualTo(RepaymentRecoveryStatus.DEAD_LETTERED);
        assertThat(fastRejected.attempts()).hasSize(1);
        assertThat(fastRejected.attempts().get(0).outcome())
                .isEqualTo(RepaymentRecoveryAttemptOutcome.CIRCUIT_OPEN_REJECTED);

        // Advance clock past circuitOpenDuration -> HALF_OPEN probe heals circuit and replays dead letter
        clock.advance(Duration.ofSeconds(31));
        assertThat(service.currentCircuitState(TENANT_A)).isEqualTo(CircuitBreakerState.HALF_OPEN);
        downstreamHealthy.set(true);

        UUID deadLetterId = exhausted.deadLetterRecord().deadLetterId();
        RepaymentRecoveryOutcome replayedDlq = service.replayDeadLetter(
                TENANT_A, deadLetterId, "servicing-operator", "corr-dlq-replay-1"
        );
        assertThat(gatewayCalls.get()).isEqualTo(4);
        assertThat(service.currentCircuitState(TENANT_A)).isEqualTo(CircuitBreakerState.CLOSED);
        assertThat(replayedDlq.status()).isEqualTo(RepaymentRecoveryStatus.RECOVERED);
        assertThat(replayedDlq.replayed()).isFalse();
        assertThat(replayedDlq.downstreamReference()).isEqualTo("dn-recovered-half-open-001");
        assertThat(replayedDlq.repaymentReceipt().interestApplied()).isEqualByComparingTo("300.00");
        assertThat(replayedDlq.repaymentReceipt().principalApplied()).isEqualByComparingTo("4000.00");
        assertThat(replayedDlq.repaymentReceipt().remainingPrincipalAfter()).isEqualByComparingTo("8000.00");

        // Replaying the same dead-letter again is idempotent (no second downstream call, no double deduction)
        RepaymentRecoveryOutcome secondDlqReplay = service.replayDeadLetter(
                TENANT_A, deadLetterId, "servicing-operator", "corr-dlq-replay-2"
        );
        assertThat(gatewayCalls.get()).isEqualTo(4);
        assertThat(secondDlqReplay.replayed()).isTrue();
        assertThat(secondDlqReplay.status()).isEqualTo(RepaymentRecoveryStatus.RECOVERED);

        RepaymentAuditVerificationReport ledgerReport = auditService.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(ledgerReport.reconciled()).isTrue();
        assertThat(ledgerReport.remainingPrincipal()).isEqualByComparingTo("8000.00");
        assertThat(ledgerReport.principalVariance()).isEqualByComparingTo("0.00");
    }

    @Test
    void quarantinesPermanentDownstreamFailureWithoutRetryAndSupportsIdempotentCompensation() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentRecoveryStore recoveryStore = new InMemoryRepaymentRecoveryStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, clock);
        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        AtomicInteger gatewayCalls = new AtomicInteger(0);
        RepaymentDownstreamGateway permanentFailGateway = (req, attempt) -> {
            gatewayCalls.incrementAndGet();
            throw new PermanentDownstreamException("CLEARING_ACCOUNT_CLOSED", "Beneficiary clearing account closed");
        };

        RepaymentReconciliationRecoveryService service = new RepaymentReconciliationRecoveryService(
                auditService, auditStore, recoveryStore, permanentFailGateway,
                RepaymentRecoveryPolicy.defaults(), clock
        );

        RepaymentRecoveryOutcome failed = service.executeWithRecovery(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-elms-191-perm-001", new BigDecimal("4300.00"),
                "AED", "owner", "corr-perm-1", 0L
        ));

        assertThat(gatewayCalls.get()).isEqualTo(1);
        assertThat(failed.status()).isEqualTo(RepaymentRecoveryStatus.DEAD_LETTERED);
        assertThat(failed.attemptsUsed()).isEqualTo(1);
        assertThat(failed.attempts().get(0).outcome()).isEqualTo(RepaymentRecoveryAttemptOutcome.PERMANENT_FAILURE);
        assertThat(auditStore.findLoan(TENANT_A, loanId).orElseThrow().remainingPrincipal())
                .isEqualByComparingTo("12000.00");

        UUID deadLetterId = failed.deadLetterRecord().deadLetterId();
        int outboxBeforeComp = recoveryStore.findOutboxEvents(TENANT_A).size();

        RepaymentRecoveryOutcome compensated = service.compensateDeadLetter(
                TENANT_A, deadLetterId, "Unrecoverable clearing rejection", "owner", "corr-comp-1"
        );
        assertThat(compensated.status()).isEqualTo(RepaymentRecoveryStatus.COMPENSATED);
        assertThat(compensated.replayed()).isFalse();
        assertThat(recoveryStore.findOutboxEvents(TENANT_A)).hasSize(outboxBeforeComp + 1);
        assertThat(auditStore.findLoan(TENANT_A, loanId).orElseThrow().remainingPrincipal())
                .isEqualByComparingTo("12000.00");

        // Second compensation is idempotent
        RepaymentRecoveryOutcome repeatedComp = service.compensateDeadLetter(
                TENANT_A, deadLetterId, "Unrecoverable clearing rejection", "owner", "corr-comp-2"
        );
        assertThat(repeatedComp.status()).isEqualTo(RepaymentRecoveryStatus.COMPENSATED);
        assertThat(repeatedComp.replayed()).isTrue();
        assertThat(recoveryStore.findOutboxEvents(TENANT_A)).hasSize(outboxBeforeComp + 1);

        // Cannot replay an already COMPENSATED dead-letter record
        assertThatThrownBy(() -> service.replayDeadLetter(TENANT_A, deadLetterId, "owner", "corr-after-comp"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("COMPENSATED");
    }

    @Test
    void rejectsOverpaymentDriftConflictStaleVersionCurrencyMismatchAndCrossTenantFailClosedBeforeDownstream() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentRecoveryStore recoveryStore = new InMemoryRepaymentRecoveryStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, clock);
        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        AtomicInteger gatewayCalls = new AtomicInteger(0);
        RepaymentDownstreamGateway healthyGateway = (req, attempt) -> {
            gatewayCalls.incrementAndGet();
            return "dn-healthy-001";
        };

        RepaymentReconciliationRecoveryService service = new RepaymentReconciliationRecoveryService(
                auditService, auditStore, recoveryStore, healthyGateway,
                RepaymentRecoveryPolicy.defaults(), clock
        );

        // Overpayment rejected fail-closed before calling downstream
        assertThatThrownBy(() -> service.executeWithRecovery(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-overpay", new BigDecimal("12600.01"),
                "AED", "owner", "corr-overpay", 0L)))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("OVERPAYMENT_EXCEEDS_PAYOFF");

        // Currency mismatch rejected fail-closed before calling downstream
        assertThatThrownBy(() -> service.executeWithRecovery(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-usd", new BigDecimal("1000.00"),
                "USD", "owner", "corr-usd", 0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("currency");

        // Stale version rejected fail-closed before calling downstream
        assertThatThrownBy(() -> service.executeWithRecovery(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-stale", new BigDecimal("1000.00"),
                "AED", "owner", "corr-stale", 4L)))
                .isInstanceOf(OptimisticLockingFailureException.class);

        // Cross-tenant rejected fail-closed before calling downstream
        assertThatThrownBy(() -> service.executeWithRecovery(new RepaymentAuditRequest(
                TENANT_B, loanId, "idem-xtenant", new BigDecimal("1000.00"),
                "AED", "owner", "corr-xt", 0L)))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("tenant");

        // Pre-existing drifted schedule rejected fail-closed before calling downstream
        UUID driftedLoanId = UUID.randomUUID();
        auditStore.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, driftedLoanId, "AED",
                new BigDecimal("5000.00"), new BigDecimal("4900.00"),
                new BigDecimal("250.00"), BigDecimal.ZERO, BigDecimal.ZERO,
                RepaymentLedgerStatus.ACTIVE, 0L, 0L, RepaymentAuditEntry.GENESIS_HASH,
                List.of(new RepaymentScheduleInstallment(1, new BigDecimal("5000.00"), new BigDecimal("250.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO))
        ));
        assertThatThrownBy(() -> service.executeWithRecovery(new RepaymentAuditRequest(
                TENANT_A, driftedLoanId, "idem-drift", new BigDecimal("500.00"),
                "AED", "owner", "corr-drift", 0L)))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("PRE_REPAYMENT_BALANCE_DRIFT");

        assertThat(gatewayCalls.get()).isZero();
        assertThat(recoveryStore.findDeadLetters(TENANT_A)).isEmpty();
        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).isEmpty();

        // Successful request followed by conflicting idempotency payload fails closed without invoking downstream again
        service.executeWithRecovery(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-conflict-191", new BigDecimal("1000.00"),
                "AED", "owner", "corr-c1", 0L));
        assertThat(gatewayCalls.get()).isEqualTo(1);

        assertThatThrownBy(() -> service.executeWithRecovery(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-conflict-191", new BigDecimal("1500.00"),
                "AED", "owner", "corr-c2", 0L)))
                .isInstanceOf(RepaymentAuditConflictException.class)
                .hasMessageContaining("idem-conflict-191");
        assertThat(gatewayCalls.get()).isEqualTo(1);
    }

    @Test
    void detectsTamperedRecoveryAttemptHashInChainVerification() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentRecoveryStore recoveryStore = new InMemoryRepaymentRecoveryStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, clock);
        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleThreeInstallmentLoan(TENANT_A, loanId));

        RepaymentReconciliationRecoveryService service = new RepaymentReconciliationRecoveryService(
                auditService, auditStore, recoveryStore, (req, attempt) -> "dn-ref-tamper",
                RepaymentRecoveryPolicy.defaults(), clock
        );

        RepaymentRecoveryOutcome outcome = service.executeWithRecovery(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-tamper-191", new BigDecimal("4300.00"),
                "AED", "owner", "corr-tamper", 0L));

        recoveryStore.seedAttempt(new RepaymentRecoveryAttempt(
                UUID.randomUUID(),
                TENANT_A,
                outcome.recoveryId(),
                loanId,
                2,
                RepaymentRecoveryAttemptOutcome.SUCCEEDED,
                "",
                0L,
                outcome.attempts().get(0).entryHash(),
                "0".repeat(64),
                clock.instant()
        ));

        RepaymentRecoveryVerificationReport report =
                service.verifyRecoveryAuditTrail(TENANT_A, outcome.recoveryId());
        assertThat(report.attemptChainIntact()).isFalse();
        assertThat(report.brokenReason()).contains("hash mismatch");
    }

    @Test
    void flywayRecoveryMigrationGherkinAndChoreographyRefAreCompliant() throws IOException {
        Path migration = Path.of("lending-runtime/src/main/resources/db/migration/V191__lend_repayment_reconciliation_recovery_rls.sql");
        if (!Files.exists(migration)) {
            migration = Path.of("src/main/resources/db/migration/V191__lend_repayment_reconciliation_recovery_rls.sql");
        }
        assertThat(migration).exists();
        String sql = Files.readString(migration);
        assertThat(sql).contains("PRIMARY KEY (tenant_id, id)");
        assertThat(sql).contains("UNIQUE (tenant_id, idempotency_key)");
        assertThat(sql).contains("UNIQUE (tenant_id, recovery_id, attempt_number)");
        assertThat(sql).contains("ENABLE ROW LEVEL SECURITY");
        assertThat(sql).contains("FORCE ROW LEVEL SECURITY");
        assertThat(sql).contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid");
        assertThat(sql).contains("evt.ln.loan.repayment-reconciliation-recovery-recorded.v1");
        assertThat(sql).contains("trg_repayment_recovery_attempts_append_only");

        Path feature = Path.of("src/test/resources/features/lend/loan_repayment_schedule_reconciliation_guard_followup_10.feature");
        if (!Files.exists(feature)) {
            feature = Path.of("../src/test/resources/features/lend/loan_repayment_schedule_reconciliation_guard_followup_10.feature");
        }
        assertThat(feature).exists();
        assertThat(Files.readString(feature)).contains("@ELMS-191");

        Path choreography = Path.of("docs/architecture/README.md");
        if (!Files.exists(choreography)) {
            choreography = Path.of("../docs/architecture/README.md");
        }
        assertThat(choreography).exists();
    }
}
