package com.loanmanagement.runtime.disbursement.recovery;

import com.loanmanagement.runtime.disbursement.audit.AuditChainVerificationReport;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditConflictException;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditEntry;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditLedgerState;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditRequest;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditTrailService;
import com.loanmanagement.runtime.disbursement.audit.InMemoryDisbursementAuditStore;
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
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Locked red-first acceptance and unit test suite for ELMS-190:
 * Loan disbursement idempotency guard and ledger reconciliation: recovery (follow-up 9).
 */
class LoanDisbursementRecoveryLockedTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Instant BASE_TIME = Instant.parse("2026-12-30T22:00:00Z");

    private static DisbursementAuditLedgerState sampleApprovedLoan(UUID tenantId, UUID loanId) {
        return new DisbursementAuditLedgerState(
                tenantId,
                loanId,
                new BigDecimal("30000.00"),
                "AED",
                false,
                0L,
                0L,
                DisbursementAuditEntry.GENESIS_HASH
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
    void recoversFromTransientDownstreamFailuresDisbursesOnceReconcilesLedgerAndReplaysIdempotently() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryDisbursementAuditStore auditStore = new InMemoryDisbursementAuditStore();
        InMemoryDisbursementRecoveryStore recoveryStore = new InMemoryDisbursementRecoveryStore();
        DisbursementAuditTrailService auditService = new DisbursementAuditTrailService(auditStore, clock);
        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleApprovedLoan(TENANT_A, loanId));

        AtomicInteger gatewayCalls = new AtomicInteger(0);
        DisbursementDownstreamGateway flakyGateway = (req, attempt) -> {
            int call = gatewayCalls.incrementAndGet();
            if (call <= 2) {
                throw new DisbursementTransientDownstreamException(
                        "DOWNSTREAM_503",
                        "Disbursement rail temporarily unavailable on attempt " + call
                );
            }
            return "dn-disb-sync-ref-001";
        };

        DisbursementRecoveryPolicy policy = new DisbursementRecoveryPolicy(
                3, Duration.ofMillis(100), Duration.ofMillis(1000), 3, Duration.ofSeconds(30)
        );
        DisbursementReconciliationRecoveryService service = new DisbursementReconciliationRecoveryService(
                auditService, auditStore, recoveryStore, flakyGateway, policy, clock
        );

        DisbursementAuditRequest request = new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-elms-190-recover-001",
                new BigDecimal("30000.00"),
                "AED",
                "owner",
                "corr-elms-190-001",
                0L
        );

        DisbursementRecoveryOutcome outcome = service.executeWithRecovery(request);

        assertThat(gatewayCalls.get()).isEqualTo(3);
        assertThat(outcome.status()).isEqualTo(DisbursementRecoveryStatus.RECOVERED);
        assertThat(outcome.attemptsUsed()).isEqualTo(3);
        assertThat(outcome.replayed()).isFalse();
        assertThat(outcome.downstreamReference()).isEqualTo("dn-disb-sync-ref-001");
        assertThat(outcome.deadLetterRecord()).isNull();
        assertThat(outcome.outboxEvent().eventType()).isEqualTo(DisbursementRecoveryOutboxEvent.EVENT_TYPE);
        assertThat(service.currentCircuitState(TENANT_A)).isEqualTo(DisbursementCircuitBreakerState.CLOSED);

        assertThat(outcome.disbursementReceipt()).isNotNull();
        assertThat(outcome.disbursementReceipt().principalAmount()).isEqualByComparingTo("30000.00");
        assertThat(outcome.disbursementReceipt().currency()).isEqualTo("AED");
        assertThat(outcome.disbursementReceipt().replayed()).isFalse();
        assertThat(outcome.disbursementReceipt().newVersion()).isEqualTo(1L);

        assertThat(outcome.attempts()).hasSize(3);
        assertThat(outcome.attempts().get(0).outcome()).isEqualTo(DisbursementRecoveryAttemptOutcome.TRANSIENT_FAILURE);
        assertThat(outcome.attempts().get(0).backoffMillis()).isEqualTo(100L);
        assertThat(outcome.attempts().get(0).previousHash()).isEqualTo(DisbursementRecoveryAttempt.GENESIS_HASH);
        assertThat(outcome.attempts().get(1).outcome()).isEqualTo(DisbursementRecoveryAttemptOutcome.TRANSIENT_FAILURE);
        assertThat(outcome.attempts().get(1).backoffMillis()).isEqualTo(200L);
        assertThat(outcome.attempts().get(1).previousHash()).isEqualTo(outcome.attempts().get(0).entryHash());
        assertThat(outcome.attempts().get(2).outcome()).isEqualTo(DisbursementRecoveryAttemptOutcome.SUCCEEDED);
        assertThat(outcome.attempts().get(2).backoffMillis()).isEqualTo(0L);
        assertThat(outcome.attempts().get(2).previousHash()).isEqualTo(outcome.attempts().get(1).entryHash());

        // Idempotent replay returns original receipt without double payout or extra downstream call
        DisbursementRecoveryOutcome replay = service.executeWithRecovery(request);
        assertThat(gatewayCalls.get()).isEqualTo(3);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.recoveryId()).isEqualTo(outcome.recoveryId());
        assertThat(replay.status()).isEqualTo(DisbursementRecoveryStatus.RECOVERED);
        assertThat(replay.downstreamReference()).isEqualTo("dn-disb-sync-ref-001");
        assertThat(replay.disbursementReceipt().disbursementId())
                .isEqualTo(outcome.disbursementReceipt().disbursementId());

        AuditChainVerificationReport ledgerReport = auditService.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(ledgerReport.chainIntact()).isTrue();
        assertThat(ledgerReport.reconciled()).isTrue();
        assertThat(ledgerReport.auditedDisbursedPrincipal()).isEqualByComparingTo("30000.00");
        assertThat(ledgerReport.variance()).isEqualByComparingTo("0.00");

        DisbursementRecoveryVerificationReport recoveryReport =
                service.verifyRecoveryAuditTrail(TENANT_A, outcome.recoveryId());
        assertThat(recoveryReport.attemptChainIntact()).isTrue();
        assertThat(recoveryReport.ledgerReconciled()).isTrue();
        assertThat(recoveryReport.totalAttempts()).isEqualTo(3);
        assertThat(recoveryReport.status()).isEqualTo(DisbursementRecoveryStatus.RECOVERED);
        assertThat(recoveryReport.brokenReason()).isEmpty();
    }

    @Test
    void opensCircuitBreakerOnRepeatedTransientFailuresQuarantinesToDeadLetterAndRecoversViaHalfOpenReplay() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryDisbursementAuditStore auditStore = new InMemoryDisbursementAuditStore();
        InMemoryDisbursementRecoveryStore recoveryStore = new InMemoryDisbursementRecoveryStore();
        DisbursementAuditTrailService auditService = new DisbursementAuditTrailService(auditStore, clock);
        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleApprovedLoan(TENANT_A, loanId));

        AtomicInteger gatewayCalls = new AtomicInteger(0);
        AtomicReference<Boolean> downstreamHealthy = new AtomicReference<>(false);
        DisbursementDownstreamGateway controllableGateway = (req, attempt) -> {
            gatewayCalls.incrementAndGet();
            if (!downstreamHealthy.get()) {
                throw new DisbursementTransientDownstreamException(
                        "DOWNSTREAM_TIMEOUT",
                        "Disbursement rail timeout"
                );
            }
            return "dn-disb-recovered-half-open-001";
        };

        DisbursementRecoveryPolicy policy = new DisbursementRecoveryPolicy(
                3, Duration.ofMillis(50), Duration.ofMillis(200), 3, Duration.ofSeconds(30)
        );
        DisbursementReconciliationRecoveryService service = new DisbursementReconciliationRecoveryService(
                auditService, auditStore, recoveryStore, controllableGateway, policy, clock
        );

        DisbursementAuditRequest firstRequest = new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-elms-190-dlq-001", new BigDecimal("30000.00"),
                "AED", "owner", "corr-dlq-1", 0L
        );

        DisbursementRecoveryOutcome exhausted = service.executeWithRecovery(firstRequest);
        assertThat(gatewayCalls.get()).isEqualTo(3);
        assertThat(exhausted.status()).isEqualTo(DisbursementRecoveryStatus.DEAD_LETTERED);
        assertThat(exhausted.disbursementReceipt()).isNull();
        assertThat(exhausted.deadLetterRecord()).isNotNull();
        assertThat(exhausted.deadLetterRecord().status()).isEqualTo(DisbursementRecoveryStatus.DEAD_LETTERED);
        assertThat(exhausted.deadLetterRecord().lastErrorCode()).isEqualTo("DOWNSTREAM_TIMEOUT");
        assertThat(service.currentCircuitState(TENANT_A)).isEqualTo(DisbursementCircuitBreakerState.OPEN);

        // Zero ledger mutation while quarantined
        assertThat(auditStore.findLoan(TENANT_A, loanId).orElseThrow().disbursed()).isFalse();
        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).isEmpty();

        // While circuit is OPEN, another request rejects fast without calling downstream
        DisbursementAuditRequest secondRequest = new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-elms-190-cb-open-002", new BigDecimal("30000.00"),
                "AED", "owner", "corr-cb-open", 0L
        );
        DisbursementRecoveryOutcome fastRejected = service.executeWithRecovery(secondRequest);
        assertThat(gatewayCalls.get()).isEqualTo(3);
        assertThat(fastRejected.status()).isEqualTo(DisbursementRecoveryStatus.DEAD_LETTERED);
        assertThat(fastRejected.attempts()).hasSize(1);
        assertThat(fastRejected.attempts().get(0).outcome())
                .isEqualTo(DisbursementRecoveryAttemptOutcome.CIRCUIT_OPEN_REJECTED);

        // Advance clock past circuitOpenDuration -> HALF_OPEN probe heals circuit and replays dead letter
        clock.advance(Duration.ofSeconds(31));
        assertThat(service.currentCircuitState(TENANT_A)).isEqualTo(DisbursementCircuitBreakerState.HALF_OPEN);
        downstreamHealthy.set(true);

        UUID deadLetterId = exhausted.deadLetterRecord().deadLetterId();
        DisbursementRecoveryOutcome replayedDlq = service.replayDeadLetter(
                TENANT_A, deadLetterId, "servicing-operator", "corr-dlq-replay-1"
        );
        assertThat(gatewayCalls.get()).isEqualTo(4);
        assertThat(service.currentCircuitState(TENANT_A)).isEqualTo(DisbursementCircuitBreakerState.CLOSED);
        assertThat(replayedDlq.status()).isEqualTo(DisbursementRecoveryStatus.RECOVERED);
        assertThat(replayedDlq.replayed()).isFalse();
        assertThat(replayedDlq.downstreamReference()).isEqualTo("dn-disb-recovered-half-open-001");
        assertThat(replayedDlq.disbursementReceipt().principalAmount()).isEqualByComparingTo("30000.00");

        // Replaying the same dead-letter again is idempotent (no second downstream call, no double payout)
        DisbursementRecoveryOutcome secondDlqReplay = service.replayDeadLetter(
                TENANT_A, deadLetterId, "servicing-operator", "corr-dlq-replay-2"
        );
        assertThat(gatewayCalls.get()).isEqualTo(4);
        assertThat(secondDlqReplay.replayed()).isTrue();
        assertThat(secondDlqReplay.status()).isEqualTo(DisbursementRecoveryStatus.RECOVERED);

        AuditChainVerificationReport ledgerReport = auditService.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(ledgerReport.reconciled()).isTrue();
        assertThat(ledgerReport.auditedDisbursedPrincipal()).isEqualByComparingTo("30000.00");
        assertThat(ledgerReport.variance()).isEqualByComparingTo("0.00");
    }

    @Test
    void quarantinesPermanentDownstreamFailureWithoutRetryAndSupportsIdempotentCompensation() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryDisbursementAuditStore auditStore = new InMemoryDisbursementAuditStore();
        InMemoryDisbursementRecoveryStore recoveryStore = new InMemoryDisbursementRecoveryStore();
        DisbursementAuditTrailService auditService = new DisbursementAuditTrailService(auditStore, clock);
        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleApprovedLoan(TENANT_A, loanId));

        AtomicInteger gatewayCalls = new AtomicInteger(0);
        DisbursementDownstreamGateway permanentFailGateway = (req, attempt) -> {
            gatewayCalls.incrementAndGet();
            throw new DisbursementPermanentDownstreamException(
                    "BENEFICIARY_IBAN_CLOSED",
                    "Beneficiary settlement IBAN closed"
            );
        };

        DisbursementReconciliationRecoveryService service = new DisbursementReconciliationRecoveryService(
                auditService, auditStore, recoveryStore, permanentFailGateway,
                DisbursementRecoveryPolicy.defaults(), clock
        );

        DisbursementRecoveryOutcome failed = service.executeWithRecovery(new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-elms-190-perm-001", new BigDecimal("30000.00"),
                "AED", "owner", "corr-perm-1", 0L
        ));

        assertThat(gatewayCalls.get()).isEqualTo(1);
        assertThat(failed.status()).isEqualTo(DisbursementRecoveryStatus.DEAD_LETTERED);
        assertThat(failed.attemptsUsed()).isEqualTo(1);
        assertThat(failed.attempts().get(0).outcome()).isEqualTo(DisbursementRecoveryAttemptOutcome.PERMANENT_FAILURE);
        assertThat(auditStore.findLoan(TENANT_A, loanId).orElseThrow().disbursed()).isFalse();

        UUID deadLetterId = failed.deadLetterRecord().deadLetterId();
        int outboxBeforeComp = recoveryStore.findOutboxEvents(TENANT_A).size();

        DisbursementRecoveryOutcome compensated = service.compensateDeadLetter(
                TENANT_A, deadLetterId, "Unrecoverable beneficiary IBAN closure", "owner", "corr-comp-1"
        );
        assertThat(compensated.status()).isEqualTo(DisbursementRecoveryStatus.COMPENSATED);
        assertThat(compensated.replayed()).isFalse();
        assertThat(recoveryStore.findOutboxEvents(TENANT_A)).hasSize(outboxBeforeComp + 1);
        assertThat(auditStore.findLoan(TENANT_A, loanId).orElseThrow().disbursed()).isFalse();

        // Second compensation is idempotent
        DisbursementRecoveryOutcome repeatedComp = service.compensateDeadLetter(
                TENANT_A, deadLetterId, "Unrecoverable beneficiary IBAN closure", "owner", "corr-comp-2"
        );
        assertThat(repeatedComp.status()).isEqualTo(DisbursementRecoveryStatus.COMPENSATED);
        assertThat(repeatedComp.replayed()).isTrue();
        assertThat(recoveryStore.findOutboxEvents(TENANT_A)).hasSize(outboxBeforeComp + 1);

        // Cannot replay an already COMPENSATED dead-letter record
        assertThatThrownBy(() -> service.replayDeadLetter(TENANT_A, deadLetterId, "owner", "corr-after-comp"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("COMPENSATED");
    }

    @Test
    void rejectsAmountMismatchCurrencyMismatchStaleVersionCrossTenantConflictAndDoubleDisbursementFailClosedBeforeDownstream() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryDisbursementAuditStore auditStore = new InMemoryDisbursementAuditStore();
        InMemoryDisbursementRecoveryStore recoveryStore = new InMemoryDisbursementRecoveryStore();
        DisbursementAuditTrailService auditService = new DisbursementAuditTrailService(auditStore, clock);
        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleApprovedLoan(TENANT_A, loanId));

        AtomicInteger gatewayCalls = new AtomicInteger(0);
        DisbursementDownstreamGateway healthyGateway = (req, attempt) -> {
            gatewayCalls.incrementAndGet();
            return "dn-disb-healthy-001";
        };

        DisbursementReconciliationRecoveryService service = new DisbursementReconciliationRecoveryService(
                auditService, auditStore, recoveryStore, healthyGateway,
                DisbursementRecoveryPolicy.defaults(), clock
        );

        // Principal amount mismatch rejected fail-closed before calling downstream
        assertThatThrownBy(() -> service.executeWithRecovery(new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-amt-mismatch", new BigDecimal("30500.00"),
                "AED", "owner", "corr-amt", 0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("principal");

        // Currency mismatch rejected fail-closed before calling downstream
        assertThatThrownBy(() -> service.executeWithRecovery(new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-usd", new BigDecimal("30000.00"),
                "USD", "owner", "corr-usd", 0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("currency");

        // Stale version rejected fail-closed before calling downstream
        assertThatThrownBy(() -> service.executeWithRecovery(new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-stale", new BigDecimal("30000.00"),
                "AED", "owner", "corr-stale", 4L)))
                .isInstanceOf(OptimisticLockingFailureException.class);

        // Cross-tenant rejected fail-closed before calling downstream
        assertThatThrownBy(() -> service.executeWithRecovery(new DisbursementAuditRequest(
                TENANT_B, loanId, "idem-xtenant", new BigDecimal("30000.00"),
                "AED", "owner", "corr-xt", 0L)))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("tenant");

        assertThat(gatewayCalls.get()).isZero();
        assertThat(recoveryStore.findDeadLetters(TENANT_A)).isEmpty();
        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).isEmpty();

        // Successful disbursement followed by conflicting idempotency payload fails closed without invoking downstream
        service.executeWithRecovery(new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-conflict-190", new BigDecimal("30000.00"),
                "AED", "owner", "corr-c1", 0L));
        assertThat(gatewayCalls.get()).isEqualTo(1);

        assertThatThrownBy(() -> service.executeWithRecovery(new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-conflict-190", new BigDecimal("31000.00"),
                "AED", "owner", "corr-c2", 0L)))
                .isInstanceOf(DisbursementAuditConflictException.class)
                .hasMessageContaining("idem-conflict-190");
        assertThat(gatewayCalls.get()).isEqualTo(1);

        // Distinct idempotency key on an already disbursed loan fails closed before calling downstream
        assertThatThrownBy(() -> service.executeWithRecovery(new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-second-payout-190", new BigDecimal("30000.00"),
                "AED", "owner", "corr-c3", 1L)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already disbursed");
        assertThat(gatewayCalls.get()).isEqualTo(1);
    }

    @Test
    void detectsTamperedRecoveryAttemptHashInChainVerification() {
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryDisbursementAuditStore auditStore = new InMemoryDisbursementAuditStore();
        InMemoryDisbursementRecoveryStore recoveryStore = new InMemoryDisbursementRecoveryStore();
        DisbursementAuditTrailService auditService = new DisbursementAuditTrailService(auditStore, clock);
        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(sampleApprovedLoan(TENANT_A, loanId));

        DisbursementReconciliationRecoveryService service = new DisbursementReconciliationRecoveryService(
                auditService, auditStore, recoveryStore, (req, attempt) -> "dn-disb-ref-tamper",
                DisbursementRecoveryPolicy.defaults(), clock
        );

        DisbursementRecoveryOutcome outcome = service.executeWithRecovery(new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-tamper-190", new BigDecimal("30000.00"),
                "AED", "owner", "corr-tamper", 0L));

        recoveryStore.seedAttempt(new DisbursementRecoveryAttempt(
                UUID.randomUUID(),
                TENANT_A,
                outcome.recoveryId(),
                loanId,
                2,
                DisbursementRecoveryAttemptOutcome.SUCCEEDED,
                "",
                0L,
                outcome.attempts().get(0).entryHash(),
                "0".repeat(64),
                clock.instant()
        ));

        DisbursementRecoveryVerificationReport report =
                service.verifyRecoveryAuditTrail(TENANT_A, outcome.recoveryId());
        assertThat(report.attemptChainIntact()).isFalse();
        assertThat(report.brokenReason()).contains("hash mismatch");
    }

    @Test
    void flywayRecoveryMigrationGherkinAndChoreographyRefAreCompliant() throws IOException {
        Path migration = Path.of("lending-runtime/src/main/resources/db/migration/V190__lend_disbursement_recovery_rls.sql");
        if (!Files.exists(migration)) {
            migration = Path.of("src/main/resources/db/migration/V190__lend_disbursement_recovery_rls.sql");
        }
        assertThat(migration).exists();
        String sql = Files.readString(migration);
        assertThat(sql).contains("PRIMARY KEY (tenant_id, id)");
        assertThat(sql).contains("UNIQUE (tenant_id, idempotency_key)");
        assertThat(sql).contains("UNIQUE (tenant_id, recovery_id, attempt_number)");
        assertThat(sql).contains("ENABLE ROW LEVEL SECURITY");
        assertThat(sql).contains("FORCE ROW LEVEL SECURITY");
        assertThat(sql).contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid");
        assertThat(sql).contains("evt.ln.loan.disbursement-recovery-recorded.v1");
        assertThat(sql).contains("trg_disbursement_recovery_attempts_append_only");

        Path feature = Path.of("src/test/resources/features/lend/loan_disbursement_idempotency_guard_followup_9.feature");
        if (!Files.exists(feature)) {
            feature = Path.of("../src/test/resources/features/lend/loan_disbursement_idempotency_guard_followup_9.feature");
        }
        assertThat(feature).exists();
        assertThat(Files.readString(feature)).contains("@ELMS-190");

        Path choreography = Path.of("docs/architecture/README.md");
        if (!Files.exists(choreography)) {
            choreography = Path.of("../docs/architecture/README.md");
        }
        assertThat(choreography).exists();
    }
}
