package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.repayment.audit.InMemoryRepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditConflictException;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditEntry;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditOutcomeStatus;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditOutboxEvent;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditTransitionType;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditVerificationReport;
import com.loanmanagement.runtime.repayment.audit.RepaymentBalanceDriftException;
import com.loanmanagement.runtime.repayment.audit.RepaymentLedgerStatus;
import com.loanmanagement.runtime.repayment.audit.RepaymentScheduleInstallment;
import com.loanmanagement.runtime.repayment.validation.RawRepaymentCommand;
import com.loanmanagement.runtime.repayment.validation.RepaymentInputValidationException;
import com.loanmanagement.runtime.repayment.validation.RepaymentValidationGuardService;
import com.loanmanagement.runtime.repayment.validation.ValidatedRepaymentReceipt;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Executable Cucumber scenario handler for ELMS-202:
 * Loan repayment schedule reconciliation and principal-interest balance check: input validation (follow-up 18).
 */
final class Elms202RepaymentValidationScenarioHandler {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2027-01-02T11:30:00Z"), ZoneOffset.UTC);
    private static final LocalDate TODAY = LocalDate.of(2027, 1, 2);

    private InMemoryRepaymentAuditStore store;
    private RepaymentValidationGuardService service;
    private UUID loanId;
    private ValidatedRepaymentReceipt firstReceipt;
    private ValidatedRepaymentReceipt replayReceipt;
    private RawRepaymentCommand malformedCommand;
    private RawRepaymentCommand tamperedReplayCommand;
    private RawRepaymentCommand overpaymentCommand;
    private Exception capturedValidationException;
    private Exception capturedConflictException;
    private Exception capturedOverpaymentException;

    void initValidScenario() {
        store = new InMemoryRepaymentAuditStore();
        service = new RepaymentValidationGuardService(store, FIXED_CLOCK);
        loanId = UUID.randomUUID();
        firstReceipt = null;
        replayReceipt = null;
        capturedValidationException = null;
        capturedConflictException = null;
        capturedOverpaymentException = null;
        seedStandardLoan();
    }

    void processValidRequest() {
        RawRepaymentCommand command = new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-cucumber-elms-202-001",
                "4300.00",
                "AED",
                "BANK_TRANSFER",
                "PAYER-REF-ELMS-202-001",
                "owner",
                "corr-cucumber-elms-202-001",
                TODAY,
                0L
        );
        firstReceipt = service.validateAndApplyRepayment(command);
        replayReceipt = service.validateAndApplyRepayment(command);
    }

    void assertAtomicAuditableOutcome() {
        assertThat(firstReceipt).isNotNull();
        assertThat(firstReceipt.replayed()).isFalse();
        assertThat(firstReceipt.paymentChannel()).isEqualTo("BANK_TRANSFER");
        assertThat(firstReceipt.payerReference()).isEqualTo("PAYER-REF-ELMS-202-001");
        assertThat(firstReceipt.valueDate()).isEqualTo(TODAY);
        assertThat(firstReceipt.commandFingerprint()).hasSize(64);
        assertThat(firstReceipt.auditReceipt().interestApplied()).isEqualByComparingTo("300.00");
        assertThat(firstReceipt.auditReceipt().principalApplied()).isEqualByComparingTo("4000.00");
        assertThat(firstReceipt.auditReceipt().remainingPrincipalAfter()).isEqualByComparingTo("8000.00");
        assertThat(firstReceipt.auditReceipt().auditEntry().sequenceNumber()).isEqualTo(1L);
        assertThat(firstReceipt.auditReceipt().auditEntry().transitionType())
                .isEqualTo(RepaymentAuditTransitionType.REPAYMENT_APPLIED);
        assertThat(firstReceipt.auditReceipt().auditEntry().outcome()).isEqualTo(RepaymentAuditOutcomeStatus.ACCEPTED);
        assertThat(firstReceipt.auditReceipt().outboxEvent().eventType())
                .isEqualTo(RepaymentAuditOutboxEvent.EVENT_TYPE);

        assertThat(replayReceipt).isNotNull();
        assertThat(replayReceipt.replayed()).isTrue();
        assertThat(replayReceipt.auditReceipt().repaymentId())
                .isEqualTo(firstReceipt.auditReceipt().repaymentId());
        assertThat(replayReceipt.auditReceipt().auditEntry().sequenceNumber()).isEqualTo(2L);
        assertThat(replayReceipt.auditReceipt().auditEntry().transitionType())
                .isEqualTo(RepaymentAuditTransitionType.REPAYMENT_REPLAYED);
        assertThat(replayReceipt.auditReceipt().auditEntry().previousHash())
                .isEqualTo(firstReceipt.auditReceipt().auditEntry().entryHash());

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(2);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(2);

        RepaymentAuditVerificationReport report = service.verifyRepaymentReconciliation(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
    }

    void initMalformedScenario() {
        store = new InMemoryRepaymentAuditStore();
        service = new RepaymentValidationGuardService(store, FIXED_CLOCK);
        loanId = UUID.randomUUID();
        capturedValidationException = null;
        capturedConflictException = null;
        capturedOverpaymentException = null;
        seedStandardLoan();

        // Seed one valid baseline repayment so zero corruption is provable on live ledger state
        service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-cucumber-elms-202-guard",
                "4300.00",
                "AED",
                "BANK_TRANSFER",
                "PAYER-REF-ELMS-202-BASE",
                "owner",
                "corr-elms-202-base",
                TODAY,
                0L
        ));

        malformedCommand = new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                " idem-bad-key ",
                "4300.005",
                "aed",
                "CASH_DROP",
                "bad ref!",
                "unauthorized-role",
                "corr-elms-202-bad",
                TODAY.minusDays(5),
                -1L
        );

        tamperedReplayCommand = new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-cucumber-elms-202-guard",
                "4300.00",
                "AED",
                "WALLET",
                "PAYER-REF-ELMS-202-BASE",
                "owner",
                "corr-elms-202-tampered",
                TODAY,
                0L
        );

        overpaymentCommand = new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-cucumber-elms-202-overpay",
                "9000.00",
                "AED",
                "BANK_TRANSFER",
                "PAYER-REF-ELMS-202-OVER",
                "owner",
                "corr-elms-202-overpay",
                TODAY,
                1L
        );
    }

    void validateMalformedRequest() {
        try {
            service.validateAndApplyRepayment(malformedCommand);
        } catch (Exception ex) {
            capturedValidationException = ex;
        }
        try {
            service.validateAndApplyRepayment(tamperedReplayCommand);
        } catch (Exception ex) {
            capturedConflictException = ex;
        }
        try {
            service.validateAndApplyRepayment(overpaymentCommand);
        } catch (Exception ex) {
            capturedOverpaymentException = ex;
        }
    }

    void assertFailClosedZeroStateCorruption() {
        assertThat(capturedValidationException)
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> {
                    RepaymentInputValidationException vex = (RepaymentInputValidationException) ex;
                    assertThat(vex.hasCode("IDEMPOTENCY_KEY_WHITESPACE")).isTrue();
                    assertThat(vex.hasCode("AMOUNT_SCALE_EXCEEDED")).isTrue();
                    assertThat(vex.hasCode("CURRENCY_FORMAT")).isTrue();
                    assertThat(vex.hasCode("PAYMENT_CHANNEL_NOT_ALLOWED")).isTrue();
                    assertThat(vex.hasCode("PAYER_REFERENCE_WHITESPACE")).isTrue();
                    assertThat(vex.hasCode("ACTOR_ROLE_UNAUTHORIZED")).isTrue();
                    assertThat(vex.hasCode("VALUE_DATE_TOO_OLD")).isTrue();
                    assertThat(vex.hasCode("EXPECTED_VERSION_NEGATIVE")).isTrue();
                });

        assertThat(capturedConflictException)
                .isInstanceOf(RepaymentAuditConflictException.class)
                .hasMessageContaining("idem-cucumber-elms-202-guard");

        assertThat(capturedOverpaymentException)
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("OVERPAYMENT_EXCEEDS_PAYOFF");

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);

        RepaymentAuditVerificationReport report = service.verifyRepaymentReconciliation(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.auditedPrincipalPaid()).isEqualByComparingTo("4000.00");
        assertThat(report.auditedInterestPaid()).isEqualByComparingTo("300.00");
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
    }

    private void seedStandardLoan() {
        List<RepaymentScheduleInstallment> installments = List.of(
                new RepaymentScheduleInstallment(
                        1,
                        new BigDecimal("4000.00"),
                        new BigDecimal("300.00"),
                        new BigDecimal("0.00"),
                        new BigDecimal("0.00")
                ),
                new RepaymentScheduleInstallment(
                        2,
                        new BigDecimal("4000.00"),
                        new BigDecimal("200.00"),
                        new BigDecimal("0.00"),
                        new BigDecimal("0.00")
                ),
                new RepaymentScheduleInstallment(
                        3,
                        new BigDecimal("4000.00"),
                        new BigDecimal("100.00"),
                        new BigDecimal("0.00"),
                        new BigDecimal("0.00")
                )
        );
        store.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A,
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
        ));
    }
}
