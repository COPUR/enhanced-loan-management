package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.repayment.audit.InMemoryRepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditEntry;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditVerificationReport;
import com.loanmanagement.runtime.repayment.audit.RepaymentBalanceDriftException;
import com.loanmanagement.runtime.repayment.audit.RepaymentLedgerStatus;
import com.loanmanagement.runtime.repayment.audit.RepaymentReconciliationAuditTrailService;
import com.loanmanagement.runtime.repayment.audit.RepaymentScheduleInstallment;
import com.loanmanagement.runtime.repayment.recovery.CircuitBreakerState;
import com.loanmanagement.runtime.repayment.recovery.InMemoryRepaymentRecoveryStore;
import com.loanmanagement.runtime.repayment.recovery.RepaymentDownstreamGateway;
import com.loanmanagement.runtime.repayment.recovery.RepaymentReconciliationRecoveryService;
import com.loanmanagement.runtime.repayment.recovery.RepaymentRecoveryAttemptOutcome;
import com.loanmanagement.runtime.repayment.recovery.RepaymentRecoveryOutcome;
import com.loanmanagement.runtime.repayment.recovery.RepaymentRecoveryOutboxEvent;
import com.loanmanagement.runtime.repayment.recovery.RepaymentRecoveryPolicy;
import com.loanmanagement.runtime.repayment.recovery.RepaymentRecoveryStatus;
import com.loanmanagement.runtime.repayment.recovery.RepaymentRecoveryVerificationReport;
import com.loanmanagement.runtime.repayment.recovery.TransientDownstreamException;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Executable Cucumber scenario handler for ELMS-191:
 * Loan repayment schedule reconciliation and principal-interest balance check: recovery (follow-up 10).
 */
final class Elms191RepaymentRecoveryScenarioHandler {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T20:00:00Z"), ZoneOffset.UTC);

    private InMemoryRepaymentAuditStore auditStore;
    private InMemoryRepaymentRecoveryStore recoveryStore;
    private RepaymentReconciliationAuditTrailService auditService;
    private RepaymentReconciliationRecoveryService recoveryService;
    private AtomicInteger gatewayCalls;
    private UUID loanId;
    private RepaymentRecoveryOutcome firstOutcome;
    private RepaymentRecoveryOutcome replayOutcome;
    private RepaymentAuditRequest overpaymentRequest;
    private Exception capturedException;

    void initValidScenario() {
        auditStore = new InMemoryRepaymentAuditStore();
        recoveryStore = new InMemoryRepaymentRecoveryStore();
        auditService = new RepaymentReconciliationAuditTrailService(auditStore, FIXED_CLOCK);
        gatewayCalls = new AtomicInteger(0);
        RepaymentDownstreamGateway transientThenHealthyGateway = (req, attempt) -> {
            int call = gatewayCalls.incrementAndGet();
            if (call <= 2) {
                throw new TransientDownstreamException("DOWNSTREAM_503", "Transient downstream timeout on attempt " + call);
            }
            return "dn-cucumber-elms-191-ref";
        };
        RepaymentRecoveryPolicy policy = new RepaymentRecoveryPolicy(
                3, Duration.ofMillis(100), Duration.ofMillis(1000), 3, Duration.ofSeconds(30)
        );
        recoveryService = new RepaymentReconciliationRecoveryService(
                auditService, auditStore, recoveryStore, transientThenHealthyGateway, policy, FIXED_CLOCK
        );
        loanId = UUID.randomUUID();
        firstOutcome = null;
        replayOutcome = null;
        capturedException = null;
        seedStandardLoan();
    }

    void processValidRequest() {
        RepaymentAuditRequest request = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-191-001",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-cucumber-elms-191-001",
                0L
        );
        firstOutcome = recoveryService.executeWithRecovery(request);
        replayOutcome = recoveryService.executeWithRecovery(request);
    }

    void assertAtomicAuditableOutcome() {
        assertThat(gatewayCalls.get()).isEqualTo(3);
        assertThat(firstOutcome).isNotNull();
        assertThat(firstOutcome.replayed()).isFalse();
        assertThat(firstOutcome.status()).isEqualTo(RepaymentRecoveryStatus.RECOVERED);
        assertThat(firstOutcome.attemptsUsed()).isEqualTo(3);
        assertThat(firstOutcome.downstreamReference()).isEqualTo("dn-cucumber-elms-191-ref");
        assertThat(firstOutcome.outboxEvent().eventType()).isEqualTo(RepaymentRecoveryOutboxEvent.EVENT_TYPE);
        assertThat(recoveryService.currentCircuitState(TENANT_A)).isEqualTo(CircuitBreakerState.CLOSED);

        assertThat(firstOutcome.attempts()).hasSize(3);
        assertThat(firstOutcome.attempts().get(0).outcome()).isEqualTo(RepaymentRecoveryAttemptOutcome.TRANSIENT_FAILURE);
        assertThat(firstOutcome.attempts().get(1).outcome()).isEqualTo(RepaymentRecoveryAttemptOutcome.TRANSIENT_FAILURE);
        assertThat(firstOutcome.attempts().get(2).outcome()).isEqualTo(RepaymentRecoveryAttemptOutcome.SUCCEEDED);

        assertThat(firstOutcome.repaymentReceipt().interestApplied()).isEqualByComparingTo("300.00");
        assertThat(firstOutcome.repaymentReceipt().principalApplied()).isEqualByComparingTo("4000.00");
        assertThat(firstOutcome.repaymentReceipt().remainingPrincipalAfter()).isEqualByComparingTo("8000.00");
        assertThat(firstOutcome.repaymentReceipt().remainingInterestAfter()).isEqualByComparingTo("300.00");

        assertThat(replayOutcome).isNotNull();
        assertThat(replayOutcome.replayed()).isTrue();
        assertThat(replayOutcome.recoveryId()).isEqualTo(firstOutcome.recoveryId());
        assertThat(replayOutcome.status()).isEqualTo(RepaymentRecoveryStatus.RECOVERED);

        RepaymentAuditVerificationReport ledgerReport = auditService.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(ledgerReport.chainIntact()).isTrue();
        assertThat(ledgerReport.scheduleBalanced()).isTrue();
        assertThat(ledgerReport.reconciled()).isTrue();
        assertThat(ledgerReport.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(ledgerReport.interestVariance()).isEqualByComparingTo("0.00");

        RepaymentRecoveryVerificationReport recoveryReport =
                recoveryService.verifyRecoveryAuditTrail(TENANT_A, firstOutcome.recoveryId());
        assertThat(recoveryReport.attemptChainIntact()).isTrue();
        assertThat(recoveryReport.ledgerReconciled()).isTrue();
        assertThat(recoveryReport.totalAttempts()).isEqualTo(3);
    }

    void initMalformedOverpaymentScenario() {
        auditStore = new InMemoryRepaymentAuditStore();
        recoveryStore = new InMemoryRepaymentRecoveryStore();
        auditService = new RepaymentReconciliationAuditTrailService(auditStore, FIXED_CLOCK);
        gatewayCalls = new AtomicInteger(0);
        recoveryService = new RepaymentReconciliationRecoveryService(
                auditService, auditStore, recoveryStore,
                (req, attempt) -> {
                    gatewayCalls.incrementAndGet();
                    return "dn-cucumber-elms-191-base";
                },
                RepaymentRecoveryPolicy.defaults(),
                FIXED_CLOCK
        );
        loanId = UUID.randomUUID();
        capturedException = null;
        seedStandardLoan();

        // Record a valid baseline repayment so the ledger has an intact reconciled state
        recoveryService.executeWithRecovery(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-191-base",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-elms-191-base",
                0L
        ));
        assertThat(gatewayCalls.get()).isEqualTo(1);

        // Overpayment exceeding remaining 8300.00 payoff must fail closed before calling downstream
        overpaymentRequest = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-191-overpay",
                new BigDecimal("8300.01"),
                "AED",
                "owner",
                "corr-elms-191-overpay",
                1L
        );
    }

    void validateMalformedRequest() {
        try {
            recoveryService.executeWithRecovery(overpaymentRequest);
        } catch (Exception ex) {
            capturedException = ex;
        }
    }

    void assertFailClosedZeroStateCorruption() {
        assertThat(capturedException)
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("OVERPAYMENT_EXCEEDS_PAYOFF");

        // Pre-flight guard must prevent any additional downstream call or dead-letter entry
        assertThat(gatewayCalls.get()).isEqualTo(1);
        assertThat(recoveryStore.findDeadLetters(TENANT_A)).isEmpty();
        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(auditStore.findOutboxEvents(TENANT_A)).hasSize(1);

        RepaymentAuditVerificationReport report = auditService.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.scheduleBalanced()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.remainingPrincipal()).isEqualByComparingTo("8000.00");
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
    }

    private void seedStandardLoan() {
        List<RepaymentScheduleInstallment> installments = List.of(
                new RepaymentScheduleInstallment(1, new BigDecimal("4000.00"), new BigDecimal("300.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO),
                new RepaymentScheduleInstallment(2, new BigDecimal("4000.00"), new BigDecimal("200.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO),
                new RepaymentScheduleInstallment(3, new BigDecimal("4000.00"), new BigDecimal("100.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO)
        );
        auditStore.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A,
                loanId,
                "AED",
                new BigDecimal("12000.00"),
                new BigDecimal("12000.00"),
                new BigDecimal("600.00"),
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                RepaymentLedgerStatus.ACTIVE,
                0L,
                0L,
                RepaymentAuditEntry.GENESIS_HASH,
                installments
        ));
    }
}
