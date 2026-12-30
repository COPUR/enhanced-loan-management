package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.disbursement.audit.AuditChainVerificationReport;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditConflictException;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditEntry;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditLedgerState;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditRequest;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditTrailService;
import com.loanmanagement.runtime.disbursement.audit.InMemoryDisbursementAuditStore;
import com.loanmanagement.runtime.disbursement.recovery.DisbursementCircuitBreakerState;
import com.loanmanagement.runtime.disbursement.recovery.DisbursementDownstreamGateway;
import com.loanmanagement.runtime.disbursement.recovery.DisbursementReconciliationRecoveryService;
import com.loanmanagement.runtime.disbursement.recovery.DisbursementRecoveryAttemptOutcome;
import com.loanmanagement.runtime.disbursement.recovery.DisbursementRecoveryOutcome;
import com.loanmanagement.runtime.disbursement.recovery.DisbursementRecoveryOutboxEvent;
import com.loanmanagement.runtime.disbursement.recovery.DisbursementRecoveryPolicy;
import com.loanmanagement.runtime.disbursement.recovery.DisbursementRecoveryStatus;
import com.loanmanagement.runtime.disbursement.recovery.DisbursementRecoveryVerificationReport;
import com.loanmanagement.runtime.disbursement.recovery.DisbursementTransientDownstreamException;
import com.loanmanagement.runtime.disbursement.recovery.InMemoryDisbursementRecoveryStore;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Executable Cucumber scenario handler for ELMS-190:
 * Loan disbursement idempotency guard and ledger reconciliation: recovery (follow-up 9).
 */
final class Elms190DisbursementRecoveryScenarioHandler {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T22:00:00Z"), ZoneOffset.UTC);

    private InMemoryDisbursementAuditStore auditStore;
    private InMemoryDisbursementRecoveryStore recoveryStore;
    private DisbursementAuditTrailService auditService;
    private DisbursementReconciliationRecoveryService recoveryService;
    private AtomicInteger gatewayCalls;
    private UUID loanId;
    private DisbursementRecoveryOutcome firstOutcome;
    private DisbursementRecoveryOutcome replayOutcome;
    private DisbursementAuditRequest conflictingIdempotencyRequest;
    private DisbursementAuditRequest secondPayoutRequest;
    private Exception capturedConflictException;
    private Exception capturedDoublePayoutException;

    void initValidScenario() {
        auditStore = new InMemoryDisbursementAuditStore();
        recoveryStore = new InMemoryDisbursementRecoveryStore();
        auditService = new DisbursementAuditTrailService(auditStore, FIXED_CLOCK);
        gatewayCalls = new AtomicInteger(0);
        DisbursementDownstreamGateway transientThenHealthyGateway = (req, attempt) -> {
            int call = gatewayCalls.incrementAndGet();
            if (call <= 2) {
                throw new DisbursementTransientDownstreamException(
                        "DOWNSTREAM_503",
                        "Transient disbursement rail timeout on attempt " + call
                );
            }
            return "dn-cucumber-elms-190-ref";
        };
        DisbursementRecoveryPolicy policy = new DisbursementRecoveryPolicy(
                3, Duration.ofMillis(100), Duration.ofMillis(1000), 3, Duration.ofSeconds(30)
        );
        recoveryService = new DisbursementReconciliationRecoveryService(
                auditService, auditStore, recoveryStore, transientThenHealthyGateway, policy, FIXED_CLOCK
        );
        loanId = UUID.randomUUID();
        firstOutcome = null;
        replayOutcome = null;
        capturedConflictException = null;
        capturedDoublePayoutException = null;
        seedStandardLoan(new BigDecimal("30000.00"));
    }

    void processValidRequest() {
        DisbursementAuditRequest request = new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-190-001",
                new BigDecimal("30000.00"),
                "AED",
                "owner",
                "corr-cucumber-elms-190-001",
                0L
        );
        firstOutcome = recoveryService.executeWithRecovery(request);
        replayOutcome = recoveryService.executeWithRecovery(request);
    }

    void assertAtomicAuditableOutcome() {
        assertThat(gatewayCalls.get()).isEqualTo(3);
        assertThat(firstOutcome).isNotNull();
        assertThat(firstOutcome.replayed()).isFalse();
        assertThat(firstOutcome.status()).isEqualTo(DisbursementRecoveryStatus.RECOVERED);
        assertThat(firstOutcome.attemptsUsed()).isEqualTo(3);
        assertThat(firstOutcome.downstreamReference()).isEqualTo("dn-cucumber-elms-190-ref");
        assertThat(firstOutcome.outboxEvent().eventType()).isEqualTo(DisbursementRecoveryOutboxEvent.EVENT_TYPE);
        assertThat(recoveryService.currentCircuitState(TENANT_A)).isEqualTo(DisbursementCircuitBreakerState.CLOSED);

        assertThat(firstOutcome.attempts()).hasSize(3);
        assertThat(firstOutcome.attempts().get(0).outcome())
                .isEqualTo(DisbursementRecoveryAttemptOutcome.TRANSIENT_FAILURE);
        assertThat(firstOutcome.attempts().get(1).outcome())
                .isEqualTo(DisbursementRecoveryAttemptOutcome.TRANSIENT_FAILURE);
        assertThat(firstOutcome.attempts().get(2).outcome())
                .isEqualTo(DisbursementRecoveryAttemptOutcome.SUCCEEDED);

        assertThat(firstOutcome.disbursementReceipt().principalAmount()).isEqualByComparingTo("30000.00");
        assertThat(firstOutcome.disbursementReceipt().currency()).isEqualTo("AED");

        assertThat(replayOutcome).isNotNull();
        assertThat(replayOutcome.replayed()).isTrue();
        assertThat(replayOutcome.recoveryId()).isEqualTo(firstOutcome.recoveryId());
        assertThat(replayOutcome.status()).isEqualTo(DisbursementRecoveryStatus.RECOVERED);
        assertThat(replayOutcome.disbursementReceipt().disbursementId())
                .isEqualTo(firstOutcome.disbursementReceipt().disbursementId());

        AuditChainVerificationReport ledgerReport = auditService.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(ledgerReport.chainIntact()).isTrue();
        assertThat(ledgerReport.reconciled()).isTrue();
        assertThat(ledgerReport.auditedDisbursedPrincipal()).isEqualByComparingTo("30000.00");
        assertThat(ledgerReport.variance()).isEqualByComparingTo("0.00");

        DisbursementRecoveryVerificationReport recoveryReport =
                recoveryService.verifyRecoveryAuditTrail(TENANT_A, firstOutcome.recoveryId());
        assertThat(recoveryReport.attemptChainIntact()).isTrue();
        assertThat(recoveryReport.ledgerReconciled()).isTrue();
        assertThat(recoveryReport.totalAttempts()).isEqualTo(3);
    }

    void initMalformedScenario() {
        auditStore = new InMemoryDisbursementAuditStore();
        recoveryStore = new InMemoryDisbursementRecoveryStore();
        auditService = new DisbursementAuditTrailService(auditStore, FIXED_CLOCK);
        gatewayCalls = new AtomicInteger(0);
        recoveryService = new DisbursementReconciliationRecoveryService(
                auditService, auditStore, recoveryStore,
                (req, attempt) -> {
                    gatewayCalls.incrementAndGet();
                    return "dn-cucumber-elms-190-base";
                },
                DisbursementRecoveryPolicy.defaults(),
                FIXED_CLOCK
        );
        loanId = UUID.randomUUID();
        capturedConflictException = null;
        capturedDoublePayoutException = null;
        seedStandardLoan(new BigDecimal("25000.00"));

        // Execute valid baseline disbursement so the loan has an intact reconciled ledger state
        firstOutcome = recoveryService.executeWithRecovery(new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-190-base",
                new BigDecimal("25000.00"),
                "AED",
                "owner",
                "corr-elms-190-base",
                0L
        ));
        assertThat(gatewayCalls.get()).isEqualTo(1);

        // Reusing same idempotency key with tampered payload must fail closed before calling downstream
        conflictingIdempotencyRequest = new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-190-base",
                new BigDecimal("26000.00"),
                "AED",
                "owner",
                "corr-elms-190-tampered",
                0L
        );

        // Attempting a second disbursement with a different key on the already disbursed loan must fail closed
        secondPayoutRequest = new DisbursementAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-190-second-payout",
                new BigDecimal("25000.00"),
                "AED",
                "owner",
                "corr-elms-190-second",
                1L
        );
    }

    void validateMalformedRequest() {
        try {
            recoveryService.executeWithRecovery(conflictingIdempotencyRequest);
        } catch (Exception ex) {
            capturedConflictException = ex;
        }
        try {
            recoveryService.executeWithRecovery(secondPayoutRequest);
        } catch (Exception ex) {
            capturedDoublePayoutException = ex;
        }
    }

    void assertFailClosedZeroStateCorruption() {
        assertThat(capturedConflictException)
                .isInstanceOf(DisbursementAuditConflictException.class)
                .hasMessageContaining("idem-cucumber-elms-190-base");
        assertThat(capturedDoublePayoutException)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already disbursed");

        // Pre-flight guards prevent any additional downstream calls or dead-letter entries
        assertThat(gatewayCalls.get()).isEqualTo(1);
        assertThat(recoveryStore.findDeadLetters(TENANT_A)).isEmpty();
        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(auditStore.findOutboxEvents(TENANT_A)).hasSize(1);

        AuditChainVerificationReport report = auditService.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.auditedDisbursedPrincipal()).isEqualByComparingTo("25000.00");
        assertThat(report.variance()).isEqualByComparingTo("0.00");
    }

    private void seedStandardLoan(BigDecimal principal) {
        auditStore.seedLoan(new DisbursementAuditLedgerState(
                TENANT_A,
                loanId,
                principal,
                "AED",
                false,
                0L,
                0L,
                DisbursementAuditEntry.GENESIS_HASH
        ));
    }
}
