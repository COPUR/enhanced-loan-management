package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.repayment.audit.InMemoryRepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditConflictException;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditEntry;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditOutboxEvent;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditOutcomeStatus;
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
 * Executable Cucumber scenario handler for ELMS-187:
 * Loan repayment schedule reconciliation and principal-interest balance check: input validation (follow-up 6).
 */
final class Elms187RepaymentValidationScenarioHandler {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T18:00:00Z"), ZoneOffset.UTC);
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 30);

    private InMemoryRepaymentAuditStore store;
    private RepaymentValidationGuardService service;
    private UUID loanId;
    private ValidatedRepaymentReceipt firstReceipt;
    private ValidatedRepaymentReceipt replayReceipt;
    private RawRepaymentCommand malformedCommand;
    private RawRepaymentCommand splitMismatchCommand;
    private RawRepaymentCommand tamperedChannelReplayCommand;
    private RawRepaymentCommand overpaymentCommand;
    private Exception capturedValidationException;
    private Exception capturedSplitMismatchException;
    private Exception capturedConflictException;
    private Exception capturedOverpaymentException;

    void initValidScenario() {
        store = new InMemoryRepaymentAuditStore();
        service = new RepaymentValidationGuardService(store, FIXED_CLOCK);
        loanId = UUID.randomUUID();
        firstReceipt = null;
        replayReceipt = null;
        capturedValidationException = null;
        capturedSplitMismatchException = null;
        capturedConflictException = null;
        capturedOverpaymentException = null;
        seedTwoInstallmentLoan();
    }

    void processValidRequest() {
        RawRepaymentCommand command = new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-cucumber-elms-187-001",
                "1050.00",
                "1000.00",
                "50.00",
                "AED",
                "DIRECT_DEBIT",
                "owner",
                "corr-cucumber-elms-187-001",
                TODAY,
                0L
        );
        firstReceipt = service.validateAndApplyRepayment(command);
        replayReceipt = service.validateAndApplyRepayment(command);
    }

    void assertAtomicAuditableOutcome() {
        assertThat(firstReceipt).isNotNull();
        assertThat(firstReceipt.replayed()).isFalse();
        assertThat(firstReceipt.paymentChannel()).isEqualTo("DIRECT_DEBIT");
        assertThat(firstReceipt.paymentValueDate()).isEqualTo(TODAY);
        assertThat(firstReceipt.commandFingerprint()).hasSize(64);
        assertThat(firstReceipt.auditReceipt().interestApplied()).isEqualByComparingTo("50.00");
        assertThat(firstReceipt.auditReceipt().principalApplied()).isEqualByComparingTo("1000.00");
        assertThat(firstReceipt.auditReceipt().auditEntry().sequenceNumber()).isEqualTo(1L);
        assertThat(firstReceipt.auditReceipt().auditEntry().transitionType())
                .isEqualTo(RepaymentAuditTransitionType.REPAYMENT_APPLIED);
        assertThat(firstReceipt.auditReceipt().auditEntry().outcome()).isEqualTo(RepaymentAuditOutcomeStatus.ACCEPTED);
        assertThat(firstReceipt.auditReceipt().outboxEvent().eventType()).isEqualTo(RepaymentAuditOutboxEvent.EVENT_TYPE);

        assertThat(replayReceipt).isNotNull();
        assertThat(replayReceipt.replayed()).isTrue();
        assertThat(replayReceipt.auditReceipt().repaymentId()).isEqualTo(firstReceipt.auditReceipt().repaymentId());
        assertThat(replayReceipt.auditReceipt().auditEntry().sequenceNumber()).isEqualTo(2L);
        assertThat(replayReceipt.auditReceipt().auditEntry().transitionType())
                .isEqualTo(RepaymentAuditTransitionType.REPAYMENT_REPLAYED);
        assertThat(replayReceipt.auditReceipt().auditEntry().previousHash())
                .isEqualTo(firstReceipt.auditReceipt().auditEntry().entryHash());

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(2);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(2);

        RepaymentAuditVerificationReport report = service.verifyRepaymentReconciliation(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.scheduleBalanced()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
    }

    void initMalformedScenario() {
        store = new InMemoryRepaymentAuditStore();
        service = new RepaymentValidationGuardService(store, FIXED_CLOCK);
        loanId = UUID.randomUUID();
        capturedValidationException = null;
        capturedSplitMismatchException = null;
        capturedConflictException = null;
        capturedOverpaymentException = null;
        seedTwoInstallmentLoan();

        // Seed a valid baseline repayment so zero state corruption is provable on intact ledger state
        service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-cucumber-elms-187-guard",
                "1050.00",
                "1000.00",
                "50.00",
                "AED",
                "DIRECT_DEBIT",
                "owner",
                "corr-elms-187-base",
                TODAY,
                0L
        ));

        malformedCommand = new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                " idem-bad-key ",
                "1050.005",
                "-1.00",
                "50.005",
                "aed",
                "CRYPTO_WIRE",
                "unauthorized-role",
                "corr-elms-187-bad",
                TODAY.minusDays(5),
                -1L
        );

        splitMismatchCommand = new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-cucumber-elms-187-split",
                "1050.00",
                "900.00",
                "50.00",
                "AED",
                "DIRECT_DEBIT",
                "owner",
                "corr-elms-187-split",
                TODAY,
                1L
        );

        tamperedChannelReplayCommand = new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-cucumber-elms-187-guard",
                "1050.00",
                "1000.00",
                "50.00",
                "AED",
                "CARD_AUTOPAY",
                "owner",
                "corr-elms-187-tampered",
                TODAY,
                0L
        );

        overpaymentCommand = new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-cucumber-elms-187-overpay",
                "1500.00",
                null,
                null,
                "AED",
                "DIRECT_DEBIT",
                "owner",
                "corr-elms-187-overpay",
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
            service.validateAndApplyRepayment(splitMismatchCommand);
        } catch (Exception ex) {
            capturedSplitMismatchException = ex;
        }
        try {
            service.validateAndApplyRepayment(tamperedChannelReplayCommand);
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
                    assertThat(vex.hasCode("SPLIT_PRINCIPAL_NEGATIVE")).isTrue();
                    assertThat(vex.hasCode("SPLIT_INTEREST_SCALE_EXCEEDED")).isTrue();
                    assertThat(vex.hasCode("CURRENCY_FORMAT")).isTrue();
                    assertThat(vex.hasCode("PAYMENT_CHANNEL_NOT_ALLOWED")).isTrue();
                    assertThat(vex.hasCode("ACTOR_ROLE_UNAUTHORIZED")).isTrue();
                    assertThat(vex.hasCode("VALUE_DATE_TOO_OLD")).isTrue();
                    assertThat(vex.hasCode("EXPECTED_VERSION_NEGATIVE")).isTrue();
                });

        assertThat(capturedSplitMismatchException)
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> assertThat(((RepaymentInputValidationException) ex).hasCode("SPLIT_SUM_MISMATCH")).isTrue());

        assertThat(capturedConflictException)
                .isInstanceOf(RepaymentAuditConflictException.class)
                .hasMessageContaining("idem-cucumber-elms-187-guard");

        assertThat(capturedOverpaymentException)
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("OVERPAYMENT_EXCEEDS_PAYOFF");

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);

        RepaymentAuditVerificationReport report = service.verifyRepaymentReconciliation(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.scheduleBalanced()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.auditedPrincipalPaid()).isEqualByComparingTo("1000.00");
        assertThat(report.auditedInterestPaid()).isEqualByComparingTo("50.00");
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
    }

    private void seedTwoInstallmentLoan() {
        store.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A,
                loanId,
                "AED",
                new BigDecimal("2000.00"),
                new BigDecimal("2000.00"),
                new BigDecimal("100.00"),
                new BigDecimal("0.00"),
                new BigDecimal("0.00"),
                RepaymentLedgerStatus.ACTIVE,
                0L,
                0L,
                RepaymentAuditEntry.GENESIS_HASH,
                List.of(
                        new RepaymentScheduleInstallment(
                                1,
                                new BigDecimal("1000.00"),
                                new BigDecimal("50.00"),
                                new BigDecimal("0.00"),
                                new BigDecimal("0.00")
                        ),
                        new RepaymentScheduleInstallment(
                                2,
                                new BigDecimal("1000.00"),
                                new BigDecimal("50.00"),
                                new BigDecimal("0.00"),
                                new BigDecimal("0.00")
                        )
                )
        ));
    }
}
