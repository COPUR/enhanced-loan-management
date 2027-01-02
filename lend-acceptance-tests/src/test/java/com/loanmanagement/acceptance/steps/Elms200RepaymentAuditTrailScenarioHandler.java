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
import com.loanmanagement.runtime.repayment.audittrail.InMemoryRepaymentAuditTrailStore;
import com.loanmanagement.runtime.repayment.audittrail.RepaymentAuditCheckpoint;
import com.loanmanagement.runtime.repayment.audittrail.RepaymentAuditTrailOutcome;
import com.loanmanagement.runtime.repayment.audittrail.RepaymentAuditTrailOutboxEvent;
import com.loanmanagement.runtime.repayment.audittrail.RepaymentAuditTrailPolicy;
import com.loanmanagement.runtime.repayment.audittrail.RepaymentAuditTrailTransitionType;
import com.loanmanagement.runtime.repayment.audittrail.RepaymentAuditTrailVerificationReport;
import com.loanmanagement.runtime.repayment.audittrail.RepaymentReconciliationAuditTrailGuardService;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Executable Cucumber scenario handler for ELMS-200:
 * Loan repayment schedule reconciliation and principal-interest balance check: audit trail (follow-up 16).
 */
final class Elms200RepaymentAuditTrailScenarioHandler {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2027-01-02T09:00:00Z"), ZoneOffset.UTC);

    private InMemoryRepaymentAuditStore auditStore;
    private InMemoryRepaymentAuditTrailStore trailStore;
    private RepaymentReconciliationAuditTrailService auditService;
    private RepaymentReconciliationAuditTrailGuardService trailService;
    private UUID loanId;
    private RepaymentAuditTrailOutcome firstOutcome;
    private RepaymentAuditTrailOutcome replayOutcome;
    private RepaymentAuditCheckpoint checkpoint;
    private RepaymentAuditRequest overpaymentRequest;
    private Exception capturedException;

    void initValidScenario() {
        auditStore = new InMemoryRepaymentAuditStore();
        trailStore = new InMemoryRepaymentAuditTrailStore();
        auditService = new RepaymentReconciliationAuditTrailService(auditStore, FIXED_CLOCK);
        trailService = new RepaymentReconciliationAuditTrailGuardService(
                auditService, auditStore, trailStore, RepaymentAuditTrailPolicy.defaults(), FIXED_CLOCK
        );
        loanId = UUID.randomUUID();
        firstOutcome = null;
        replayOutcome = null;
        checkpoint = null;
        capturedException = null;
        seedStandardLoan();
    }

    void processValidRequest() {
        RepaymentAuditRequest initial = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-200-001",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-cucumber-elms-200-001",
                0L
        );
        RepaymentAuditRequest retry = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-200-001",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-cucumber-elms-200-002",
                0L
        );
        firstOutcome = trailService.executeAndRecordAuditTrail(initial);
        replayOutcome = trailService.executeAndRecordAuditTrail(retry);
        checkpoint = trailService.sealAuditCheckpoint(
                TENANT_A, loanId, "compliance-auditor", "corr-cucumber-elms-200-seal"
        );
    }

    void assertAtomicAuditableOutcome() {
        assertThat(firstOutcome).isNotNull();
        assertThat(firstOutcome.replayed()).isFalse();
        assertThat(firstOutcome.repaymentReceipt().interestApplied()).isEqualByComparingTo("300.00");
        assertThat(firstOutcome.repaymentReceipt().principalApplied()).isEqualByComparingTo("4000.00");
        assertThat(firstOutcome.trailRecord().trailSequence()).isEqualTo(1L);
        assertThat(firstOutcome.trailRecord().transitionType())
                .isEqualTo(RepaymentAuditTrailTransitionType.REPAYMENT_ALLOCATED);
        assertThat(firstOutcome.trailRecord().remainingPrincipalBefore()).isEqualByComparingTo("12000.00");
        assertThat(firstOutcome.trailRecord().remainingPrincipalAfter()).isEqualByComparingTo("8000.00");
        assertThat(firstOutcome.outboxEvent().eventType()).isEqualTo(RepaymentAuditTrailOutboxEvent.EVENT_TYPE);

        assertThat(replayOutcome).isNotNull();
        assertThat(replayOutcome.replayed()).isTrue();
        assertThat(replayOutcome.trailRecord().trailSequence()).isEqualTo(2L);
        assertThat(replayOutcome.trailRecord().transitionType())
                .isEqualTo(RepaymentAuditTrailTransitionType.REPAYMENT_REPLAY_ATTESTED);
        assertThat(replayOutcome.trailRecord().principalApplied()).isEqualByComparingTo("0.00");
        assertThat(replayOutcome.trailRecord().interestApplied()).isEqualByComparingTo("0.00");
        assertThat(replayOutcome.trailRecord().previousHash()).isEqualTo(firstOutcome.trailRecord().recordHash());

        assertThat(checkpoint).isNotNull();
        assertThat(checkpoint.checkpointNumber()).isEqualTo(1L);
        assertThat(checkpoint.fromSequence()).isEqualTo(1L);
        assertThat(checkpoint.toSequence()).isEqualTo(2L);
        assertThat(checkpoint.checkpointRootHash()).hasSize(64);
        assertThat(trailStore.findTrailRecords(TENANT_A, loanId)).hasSize(3);
        assertThat(trailStore.findOutboxEvents(TENANT_A)).hasSize(3);

        RepaymentAuditTrailVerificationReport report = trailService.verifyComplianceAuditTrail(TENANT_A, loanId);
        assertThat(report.fullyVerified()).isTrue();
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.snapshotContinuityIntact()).isTrue();
        assertThat(report.checkpointsIntact()).isTrue();
        assertThat(report.scheduleBalanced()).isTrue();
        assertThat(report.ledgerReconciled()).isTrue();
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
    }

    void initMalformedOverpaymentScenario() {
        auditStore = new InMemoryRepaymentAuditStore();
        trailStore = new InMemoryRepaymentAuditTrailStore();
        auditService = new RepaymentReconciliationAuditTrailService(auditStore, FIXED_CLOCK);
        trailService = new RepaymentReconciliationAuditTrailGuardService(
                auditService, auditStore, trailStore, RepaymentAuditTrailPolicy.defaults(), FIXED_CLOCK
        );
        loanId = UUID.randomUUID();
        capturedException = null;
        seedStandardLoan();

        trailService.executeAndRecordAuditTrail(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-200-base",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-elms-200-base",
                0L
        ));

        overpaymentRequest = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-200-overpay",
                new BigDecimal("8300.01"),
                "AED",
                "owner",
                "corr-elms-200-overpay",
                1L
        );
    }

    void validateMalformedRequest() {
        try {
            trailService.executeAndRecordAuditTrail(overpaymentRequest);
        } catch (Exception ex) {
            capturedException = ex;
        }
    }

    void assertFailClosedZeroStateCorruption() {
        assertThat(capturedException)
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("OVERPAYMENT_EXCEEDS_PAYOFF");

        assertThat(trailStore.findTrailRecords(TENANT_A, loanId)).hasSize(1);
        assertThat(trailStore.findOutboxEvents(TENANT_A)).hasSize(1);
        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);

        RepaymentAuditVerificationReport ledgerReport = auditService.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(ledgerReport.reconciled()).isTrue();
        assertThat(ledgerReport.remainingPrincipal()).isEqualByComparingTo("8000.00");

        RepaymentAuditTrailVerificationReport report = trailService.verifyComplianceAuditTrail(TENANT_A, loanId);
        assertThat(report.fullyVerified()).isTrue();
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
