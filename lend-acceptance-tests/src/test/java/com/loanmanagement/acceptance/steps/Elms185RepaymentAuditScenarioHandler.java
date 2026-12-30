package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.repayment.audit.InMemoryRepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditEntry;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditOutcomeStatus;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditOutboxEvent;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditReceipt;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditTransitionType;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditVerificationReport;
import com.loanmanagement.runtime.repayment.audit.RepaymentBalanceDriftException;
import com.loanmanagement.runtime.repayment.audit.RepaymentLedgerStatus;
import com.loanmanagement.runtime.repayment.audit.RepaymentReconciliationAuditTrailService;
import com.loanmanagement.runtime.repayment.audit.RepaymentScheduleInstallment;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Executable Cucumber scenario handler for ELMS-185:
 * Loan repayment schedule reconciliation and principal-interest balance check: audit trail (follow-up 4).
 */
final class Elms185RepaymentAuditScenarioHandler {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T19:00:00Z"), ZoneOffset.UTC);

    private InMemoryRepaymentAuditStore store;
    private RepaymentReconciliationAuditTrailService service;
    private UUID loanId;
    private RepaymentAuditReceipt firstReceipt;
    private RepaymentAuditReceipt replayReceipt;
    private RepaymentAuditRequest overpaymentRequest;
    private Exception capturedException;

    void initValidScenario() {
        store = new InMemoryRepaymentAuditStore();
        service = new RepaymentReconciliationAuditTrailService(store, FIXED_CLOCK);
        loanId = UUID.randomUUID();
        firstReceipt = null;
        replayReceipt = null;
        capturedException = null;
        seedStandardLoan();
    }

    void processValidRequest() {
        RepaymentAuditRequest request = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-185-001",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-cucumber-elms-185-001",
                0L
        );
        firstReceipt = service.recordAndApplyRepayment(request);
        replayReceipt = service.recordAndApplyRepayment(request);
    }

    void assertAtomicAuditableOutcome() {
        assertThat(firstReceipt).isNotNull();
        assertThat(firstReceipt.replayed()).isFalse();
        assertThat(firstReceipt.interestApplied()).isEqualByComparingTo("300.00");
        assertThat(firstReceipt.principalApplied()).isEqualByComparingTo("4000.00");
        assertThat(firstReceipt.remainingPrincipalAfter()).isEqualByComparingTo("8000.00");
        assertThat(firstReceipt.remainingInterestAfter()).isEqualByComparingTo("300.00");
        assertThat(firstReceipt.loanStatusAfter()).isEqualTo(RepaymentLedgerStatus.ACTIVE);
        assertThat(firstReceipt.auditEntry().sequenceNumber()).isEqualTo(1L);
        assertThat(firstReceipt.auditEntry().transitionType()).isEqualTo(RepaymentAuditTransitionType.REPAYMENT_APPLIED);
        assertThat(firstReceipt.auditEntry().outcome()).isEqualTo(RepaymentAuditOutcomeStatus.ACCEPTED);
        assertThat(firstReceipt.outboxEvent().eventType()).isEqualTo(RepaymentAuditOutboxEvent.EVENT_TYPE);

        assertThat(replayReceipt).isNotNull();
        assertThat(replayReceipt.replayed()).isTrue();
        assertThat(replayReceipt.repaymentId()).isEqualTo(firstReceipt.repaymentId());
        assertThat(replayReceipt.auditEntry().sequenceNumber()).isEqualTo(2L);
        assertThat(replayReceipt.auditEntry().transitionType()).isEqualTo(RepaymentAuditTransitionType.REPAYMENT_REPLAYED);
        assertThat(replayReceipt.auditEntry().previousHash()).isEqualTo(firstReceipt.auditEntry().entryHash());

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(2);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(2);

        RepaymentAuditVerificationReport report = service.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.scheduleBalanced()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
    }

    void initMalformedOverpaymentScenario() {
        store = new InMemoryRepaymentAuditStore();
        service = new RepaymentReconciliationAuditTrailService(store, FIXED_CLOCK);
        loanId = UUID.randomUUID();
        capturedException = null;
        seedStandardLoan();

        // First record a valid repayment so the ledger has an intact baseline audit trail
        service.recordAndApplyRepayment(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-185-base",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-elms-185-base",
                0L
        ));

        // Overpayment exceeding the remaining 8300.00 payoff must fail closed
        overpaymentRequest = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-185-overpay",
                new BigDecimal("8300.01"),
                "AED",
                "owner",
                "corr-elms-185-overpay",
                1L
        );
    }

    void validateMalformedRequest() {
        try {
            service.recordAndApplyRepayment(overpaymentRequest);
        } catch (Exception ex) {
            capturedException = ex;
        }
    }

    void assertFailClosedZeroStateCorruption() {
        assertThat(capturedException)
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("OVERPAYMENT_EXCEEDS_PAYOFF");

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);

        RepaymentAuditVerificationReport report = service.verifyAuditTrailAndReconcile(TENANT_A, loanId);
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
        store.seedLoan(new RepaymentAuditLedgerState(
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
