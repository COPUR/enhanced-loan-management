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
import com.loanmanagement.runtime.repayment.idempotency.InMemoryRepaymentIdempotencyStore;
import com.loanmanagement.runtime.repayment.idempotency.RepaymentIdempotencyEventType;
import com.loanmanagement.runtime.repayment.idempotency.RepaymentIdempotencyOutcome;
import com.loanmanagement.runtime.repayment.idempotency.RepaymentIdempotencyOutboxEvent;
import com.loanmanagement.runtime.repayment.idempotency.RepaymentIdempotencyPolicy;
import com.loanmanagement.runtime.repayment.idempotency.RepaymentIdempotencyStatus;
import com.loanmanagement.runtime.repayment.idempotency.RepaymentIdempotencyVerificationReport;
import com.loanmanagement.runtime.repayment.idempotency.RepaymentReconciliationIdempotencyService;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Executable Cucumber scenario handler for ELMS-198:
 * Loan repayment schedule reconciliation and principal-interest balance check: idempotency (follow-up 14).
 */
final class Elms198RepaymentIdempotencyScenarioHandler {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2027-01-02T03:00:00Z"), ZoneOffset.UTC);

    private InMemoryRepaymentAuditStore auditStore;
    private InMemoryRepaymentIdempotencyStore idempotencyStore;
    private RepaymentReconciliationAuditTrailService auditService;
    private RepaymentReconciliationIdempotencyService idempotencyService;
    private UUID loanId;
    private RepaymentIdempotencyOutcome firstOutcome;
    private RepaymentIdempotencyOutcome replayOutcome;
    private RepaymentAuditRequest overpaymentRequest;
    private Exception capturedException;

    void initValidScenario() {
        auditStore = new InMemoryRepaymentAuditStore();
        idempotencyStore = new InMemoryRepaymentIdempotencyStore();
        auditService = new RepaymentReconciliationAuditTrailService(auditStore, FIXED_CLOCK);
        idempotencyService = new RepaymentReconciliationIdempotencyService(
                auditService, auditStore, idempotencyStore, RepaymentIdempotencyPolicy.defaults(), FIXED_CLOCK
        );
        loanId = UUID.randomUUID();
        firstOutcome = null;
        replayOutcome = null;
        capturedException = null;
        seedStandardLoan();
    }

    void processValidRequest() {
        RepaymentAuditRequest initial = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-198-001",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-cucumber-elms-198-001",
                0L
        );
        RepaymentAuditRequest retry = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-198-001",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-cucumber-elms-198-002",
                0L
        );
        firstOutcome = idempotencyService.executeIdempotently(initial);
        replayOutcome = idempotencyService.executeIdempotently(retry);
    }

    void assertAtomicAuditableOutcome() {
        assertThat(firstOutcome).isNotNull();
        assertThat(firstOutcome.replayed()).isFalse();
        assertThat(firstOutcome.status()).isEqualTo(RepaymentIdempotencyStatus.COMPLETED);
        assertThat(firstOutcome.replayCount()).isEqualTo(0);
        assertThat(firstOutcome.latestEvent().eventType()).isEqualTo(RepaymentIdempotencyEventType.REPAYMENT_COMMITTED);
        assertThat(firstOutcome.outboxEvent().eventType()).isEqualTo(RepaymentIdempotencyOutboxEvent.EVENT_TYPE);
        assertThat(firstOutcome.repaymentReceipt().interestApplied()).isEqualByComparingTo("300.00");
        assertThat(firstOutcome.repaymentReceipt().principalApplied()).isEqualByComparingTo("4000.00");
        assertThat(firstOutcome.repaymentReceipt().remainingPrincipalAfter()).isEqualByComparingTo("8000.00");
        assertThat(firstOutcome.repaymentReceipt().remainingInterestAfter()).isEqualByComparingTo("300.00");

        assertThat(replayOutcome).isNotNull();
        assertThat(replayOutcome.replayed()).isTrue();
        assertThat(replayOutcome.replayCount()).isEqualTo(1);
        assertThat(replayOutcome.recordId()).isEqualTo(firstOutcome.recordId());
        assertThat(replayOutcome.repaymentReceipt().repaymentId())
                .isEqualTo(firstOutcome.repaymentReceipt().repaymentId());
        assertThat(replayOutcome.latestEvent().eventType()).isEqualTo(RepaymentIdempotencyEventType.IDEMPOTENT_REPLAY);

        // Zero duplicate ledger mutation on repeated idempotent request
        assertThat(auditStore.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(idempotencyStore.findOutboxEvents(TENANT_A)).hasSize(3);

        RepaymentIdempotencyVerificationReport report =
                idempotencyService.verifyIdempotencyAuditAndReconcile(TENANT_A, firstOutcome.recordId());
        assertThat(report.eventChainIntact()).isTrue();
        assertThat(report.ledgerReconciled()).isTrue();
        assertThat(report.scheduleBalanced()).isTrue();
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
        assertThat(report.totalEvents()).isEqualTo(3);
        assertThat(report.replayCount()).isEqualTo(1);
    }

    void initMalformedOverpaymentScenario() {
        auditStore = new InMemoryRepaymentAuditStore();
        idempotencyStore = new InMemoryRepaymentIdempotencyStore();
        auditService = new RepaymentReconciliationAuditTrailService(auditStore, FIXED_CLOCK);
        idempotencyService = new RepaymentReconciliationIdempotencyService(
                auditService, auditStore, idempotencyStore, RepaymentIdempotencyPolicy.defaults(), FIXED_CLOCK
        );
        loanId = UUID.randomUUID();
        capturedException = null;
        seedStandardLoan();

        // Record a valid baseline repayment so the ledger has an intact reconciled state
        idempotencyService.executeIdempotently(new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-198-base",
                new BigDecimal("4300.00"),
                "AED",
                "owner",
                "corr-elms-198-base",
                0L
        ));

        // Overpayment exceeding remaining 8300.00 payoff must fail closed pre-flight without mutating ledger
        overpaymentRequest = new RepaymentAuditRequest(
                TENANT_A,
                loanId,
                "idem-cucumber-elms-198-overpay",
                new BigDecimal("8300.01"),
                "AED",
                "owner",
                "corr-elms-198-overpay",
                1L
        );
    }

    void validateMalformedRequest() {
        try {
            idempotencyService.executeIdempotently(overpaymentRequest);
        } catch (Exception ex) {
            capturedException = ex;
        }
    }

    void assertFailClosedZeroStateCorruption() {
        assertThat(capturedException)
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("OVERPAYMENT_EXCEEDS_PAYOFF");

        assertThat(idempotencyStore.findByKey(TENANT_A, "idem-cucumber-elms-198-overpay")).isEmpty();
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
