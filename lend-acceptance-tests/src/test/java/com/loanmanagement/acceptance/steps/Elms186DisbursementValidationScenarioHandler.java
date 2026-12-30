package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.disbursement.audit.AuditChainVerificationReport;
import com.loanmanagement.runtime.disbursement.audit.AuditOutcomeStatus;
import com.loanmanagement.runtime.disbursement.audit.AuditTransitionType;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditConflictException;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditEntry;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditLedgerState;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditOutboxEvent;
import com.loanmanagement.runtime.disbursement.audit.InMemoryDisbursementAuditStore;
import com.loanmanagement.runtime.disbursement.validation.DisbursementInputValidationException;
import com.loanmanagement.runtime.disbursement.validation.DisbursementValidationGuardService;
import com.loanmanagement.runtime.disbursement.validation.RawDisbursementCommand;
import com.loanmanagement.runtime.disbursement.validation.ValidatedDisbursementReceipt;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Executable Cucumber scenario handler for ELMS-186:
 * Loan disbursement idempotency guard and ledger reconciliation: input validation (follow-up 5).
 */
final class Elms186DisbursementValidationScenarioHandler {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final String VALID_UAE_IBAN_A = "AE070331234567890123456";
    private static final String VALID_UAE_IBAN_B = "AE490339876543210987654";
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T16:00:00Z"), ZoneOffset.UTC);
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 30);

    private InMemoryDisbursementAuditStore store;
    private DisbursementValidationGuardService service;
    private UUID loanId;
    private ValidatedDisbursementReceipt firstReceipt;
    private ValidatedDisbursementReceipt replayReceipt;
    private RawDisbursementCommand malformedCommand;
    private RawDisbursementCommand tamperedIbanReplayCommand;
    private Exception capturedValidationException;
    private Exception capturedConflictException;

    void initValidScenario() {
        store = new InMemoryDisbursementAuditStore();
        service = new DisbursementValidationGuardService(store, FIXED_CLOCK);
        loanId = UUID.randomUUID();
        firstReceipt = null;
        replayReceipt = null;
        capturedValidationException = null;
        capturedConflictException = null;
        seedStandardLoan(new BigDecimal("30000.00"));
    }

    void processValidRequest() {
        RawDisbursementCommand command = new RawDisbursementCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-cucumber-elms-186-001",
                "30000.00",
                "AED",
                VALID_UAE_IBAN_A,
                "owner",
                "corr-cucumber-elms-186-001",
                TODAY,
                0L
        );
        firstReceipt = service.validateAndDisburse(command);
        replayReceipt = service.validateAndDisburse(command);
    }

    void assertAtomicAuditableOutcome() {
        assertThat(firstReceipt).isNotNull();
        assertThat(firstReceipt.replayed()).isFalse();
        assertThat(firstReceipt.beneficiaryIban()).isEqualTo(VALID_UAE_IBAN_A);
        assertThat(firstReceipt.valueDate()).isEqualTo(TODAY);
        assertThat(firstReceipt.commandFingerprint()).hasSize(64);
        assertThat(firstReceipt.auditReceipt().auditEntry().sequenceNumber()).isEqualTo(1L);
        assertThat(firstReceipt.auditReceipt().auditEntry().transitionType())
                .isEqualTo(AuditTransitionType.DISBURSEMENT_EXECUTED);
        assertThat(firstReceipt.auditReceipt().auditEntry().outcome()).isEqualTo(AuditOutcomeStatus.ACCEPTED);
        assertThat(firstReceipt.auditReceipt().outboxEvent().eventType())
                .isEqualTo(DisbursementAuditOutboxEvent.EVENT_TYPE);

        assertThat(replayReceipt).isNotNull();
        assertThat(replayReceipt.replayed()).isTrue();
        assertThat(replayReceipt.auditReceipt().disbursementId())
                .isEqualTo(firstReceipt.auditReceipt().disbursementId());
        assertThat(replayReceipt.auditReceipt().auditEntry().sequenceNumber()).isEqualTo(2L);
        assertThat(replayReceipt.auditReceipt().auditEntry().transitionType())
                .isEqualTo(AuditTransitionType.DISBURSEMENT_REPLAYED);
        assertThat(replayReceipt.auditReceipt().auditEntry().previousHash())
                .isEqualTo(firstReceipt.auditReceipt().auditEntry().entryHash());

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(2);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(2);

        AuditChainVerificationReport report = service.verifyDisbursementReconciliation(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.variance()).isEqualByComparingTo("0.00");
    }

    void initMalformedScenario() {
        store = new InMemoryDisbursementAuditStore();
        service = new DisbursementValidationGuardService(store, FIXED_CLOCK);
        loanId = UUID.randomUUID();
        capturedValidationException = null;
        capturedConflictException = null;
        seedStandardLoan(new BigDecimal("15000.00"));

        // Seed a valid baseline disbursement so zero state corruption is provable on intact ledger state
        service.validateAndDisburse(new RawDisbursementCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-cucumber-elms-186-guard",
                "15000.00",
                "AED",
                VALID_UAE_IBAN_A,
                "owner",
                "corr-elms-186-base",
                TODAY,
                0L
        ));

        malformedCommand = new RawDisbursementCommand(
                TENANT_A.toString(),
                loanId.toString(),
                " idem-bad-key ",
                "15000.005",
                "aed",
                "AE990331234567890123456",
                "unauthorized-role",
                "corr-elms-186-bad",
                TODAY.minusDays(5),
                -1L
        );

        tamperedIbanReplayCommand = new RawDisbursementCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-cucumber-elms-186-guard",
                "15000.00",
                "AED",
                VALID_UAE_IBAN_B,
                "owner",
                "corr-elms-186-tampered",
                TODAY,
                0L
        );
    }

    void validateMalformedRequest() {
        try {
            service.validateAndDisburse(malformedCommand);
        } catch (Exception ex) {
            capturedValidationException = ex;
        }
        try {
            service.validateAndDisburse(tamperedIbanReplayCommand);
        } catch (Exception ex) {
            capturedConflictException = ex;
        }
    }

    void assertFailClosedZeroStateCorruption() {
        assertThat(capturedValidationException)
                .isInstanceOf(DisbursementInputValidationException.class)
                .satisfies(ex -> {
                    DisbursementInputValidationException vex = (DisbursementInputValidationException) ex;
                    assertThat(vex.hasCode("IDEMPOTENCY_KEY_WHITESPACE")).isTrue();
                    assertThat(vex.hasCode("AMOUNT_SCALE_EXCEEDED")).isTrue();
                    assertThat(vex.hasCode("CURRENCY_FORMAT")).isTrue();
                    assertThat(vex.hasCode("IBAN_INVALID")).isTrue();
                    assertThat(vex.hasCode("ACTOR_ROLE_UNAUTHORIZED")).isTrue();
                    assertThat(vex.hasCode("VALUE_DATE_TOO_OLD")).isTrue();
                    assertThat(vex.hasCode("EXPECTED_VERSION_NEGATIVE")).isTrue();
                });

        assertThat(capturedConflictException)
                .isInstanceOf(DisbursementAuditConflictException.class)
                .hasMessageContaining("idem-cucumber-elms-186-guard");

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);

        AuditChainVerificationReport report = service.verifyDisbursementReconciliation(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.auditedDisbursedPrincipal()).isEqualByComparingTo("15000.00");
        assertThat(report.variance()).isEqualByComparingTo("0.00");
    }

    private void seedStandardLoan(BigDecimal principal) {
        store.seedLoan(new DisbursementAuditLedgerState(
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
