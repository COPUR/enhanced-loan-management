package com.loanmanagement.runtime.disbursement.validation;

import com.loanmanagement.runtime.disbursement.audit.AuditChainVerificationReport;
import com.loanmanagement.runtime.disbursement.audit.AuditOutcomeStatus;
import com.loanmanagement.runtime.disbursement.audit.AuditTransitionType;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditConflictException;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditEntry;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditLedgerState;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditOutboxEvent;
import com.loanmanagement.runtime.disbursement.audit.InMemoryDisbursementAuditStore;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Locked red-first acceptance & unit test suite for ELMS-186:
 * Loan disbursement idempotency guard and ledger reconciliation: input validation (follow-up 5).
 */
class LoanDisbursementInputValidationLockedTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final String VALID_UAE_IBAN_A = "AE070331234567890123456";
    private static final String VALID_UAE_IBAN_B = "AE490339876543210987654";
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T16:00:00Z"), ZoneOffset.UTC);
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 30);

    @Test
    void acceptsValidRawDisbursementCommandAtomicallyAndReconcilesLedger() {
        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        UUID loanId = UUID.randomUUID();
        seedLoan(store, TENANT_A, loanId, new BigDecimal("30000.00"), "AED");

        DisbursementValidationGuardService service = new DisbursementValidationGuardService(store, FIXED_CLOCK);

        ValidatedDisbursementReceipt receipt = service.validateAndDisburse(new RawDisbursementCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-186-001",
                "30000.00",
                "AED",
                VALID_UAE_IBAN_A,
                "owner",
                "corr-elms-186-001",
                TODAY,
                0L
        ));

        assertThat(receipt.replayed()).isFalse();
        assertThat(receipt.beneficiaryIban()).isEqualTo(VALID_UAE_IBAN_A);
        assertThat(receipt.valueDate()).isEqualTo(TODAY);
        assertThat(receipt.commandFingerprint()).hasSize(64);
        assertThat(receipt.auditReceipt().principalAmount()).isEqualByComparingTo("30000.00");
        assertThat(receipt.auditReceipt().currency()).isEqualTo("AED");
        assertThat(receipt.auditReceipt().auditEntry().sequenceNumber()).isEqualTo(1L);
        assertThat(receipt.auditReceipt().auditEntry().transitionType()).isEqualTo(AuditTransitionType.DISBURSEMENT_EXECUTED);
        assertThat(receipt.auditReceipt().auditEntry().outcome()).isEqualTo(AuditOutcomeStatus.ACCEPTED);
        assertThat(receipt.auditReceipt().outboxEvent().eventType()).isEqualTo(DisbursementAuditOutboxEvent.EVENT_TYPE);

        AuditChainVerificationReport report = service.verifyDisbursementReconciliation(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.variance()).isEqualByComparingTo("0.00");
    }

    @Test
    void duplicateIdempotencyKeyReturnsOriginalReceiptWithoutDoublePayout() {
        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        UUID loanId = UUID.randomUUID();
        seedLoan(store, TENANT_A, loanId, new BigDecimal("18500.25"), "AED");

        DisbursementValidationGuardService service = new DisbursementValidationGuardService(store, FIXED_CLOCK);
        RawDisbursementCommand command = new RawDisbursementCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-186-replay-001",
                "18500.25",
                "AED",
                VALID_UAE_IBAN_A,
                "disbursement-service",
                "corr-elms-186-replay-001",
                TODAY,
                0L
        );

        ValidatedDisbursementReceipt first = service.validateAndDisburse(command);
        ValidatedDisbursementReceipt replay = service.validateAndDisburse(command);

        assertThat(first.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.auditReceipt().disbursementId()).isEqualTo(first.auditReceipt().disbursementId());
        assertThat(replay.commandFingerprint()).isEqualTo(first.commandFingerprint());
        assertThat(replay.auditReceipt().auditEntry().sequenceNumber()).isEqualTo(2L);
        assertThat(replay.auditReceipt().auditEntry().transitionType()).isEqualTo(AuditTransitionType.DISBURSEMENT_REPLAYED);
        assertThat(replay.auditReceipt().auditEntry().previousHash()).isEqualTo(first.auditReceipt().auditEntry().entryHash());

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(2);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(2);

        AuditChainVerificationReport report = service.verifyDisbursementReconciliation(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.auditedDisbursedPrincipal()).isEqualByComparingTo("18500.25");
        assertThat(report.variance()).isEqualByComparingTo("0.00");
    }

    @Test
    void rejectsTamperedBeneficiaryIbanOrValueDateOnSameIdempotencyKeyFailClosed() {
        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        UUID loanId = UUID.randomUUID();
        seedLoan(store, TENANT_A, loanId, new BigDecimal("14000.00"), "AED");

        DisbursementValidationGuardService service = new DisbursementValidationGuardService(store, FIXED_CLOCK);
        service.validateAndDisburse(new RawDisbursementCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-186-conflict",
                "14000.00",
                "AED",
                VALID_UAE_IBAN_A,
                "owner",
                "corr-elms-186-legit",
                TODAY,
                0L
        ));

        // Same idempotency key + same amount/currency/role, but tampered beneficiary IBAN
        assertThatThrownBy(() -> service.validateAndDisburse(new RawDisbursementCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-186-conflict",
                "14000.00",
                "AED",
                VALID_UAE_IBAN_B,
                "owner",
                "corr-elms-186-tampered-iban",
                TODAY,
                0L
        )))
                .isInstanceOf(DisbursementAuditConflictException.class)
                .hasMessageContaining("idem-elms-186-conflict");

        // Same idempotency key + tampered value date
        assertThatThrownBy(() -> service.validateAndDisburse(new RawDisbursementCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-186-conflict",
                "14000.00",
                "AED",
                VALID_UAE_IBAN_A,
                "owner",
                "corr-elms-186-tampered-date",
                TODAY.plusDays(1),
                0L
        )))
                .isInstanceOf(DisbursementAuditConflictException.class)
                .hasMessageContaining("idem-elms-186-conflict");

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);
        AuditChainVerificationReport report = service.verifyDisbursementReconciliation(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.variance()).isEqualByComparingTo("0.00");
    }

    @Test
    void rejectsMalformedInputsAndPolicyViolationsFailClosedWithStructuredViolationsAndZeroMutation() {
        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        UUID loanId = UUID.randomUUID();
        seedLoan(store, TENANT_A, loanId, new BigDecimal("9500.00"), "AED");

        DisbursementValidationGuardService service = new DisbursementValidationGuardService(store, FIXED_CLOCK);

        // Multi-violation malformed payload
        RawDisbursementCommand malformed = new RawDisbursementCommand(
                "00000000-0000-0000-0000-000000000000",
                "not-a-uuid",
                " idem-bad\r\n ",
                "1000.005",
                "aed",
                "AE990331234567890123456",
                "super-admin",
                " ",
                TODAY.minusDays(10),
                -1L
        );

        assertThatThrownBy(() -> service.validateAndDisburse(malformed))
                .isInstanceOf(DisbursementInputValidationException.class)
                .satisfies(ex -> {
                    DisbursementInputValidationException vex = (DisbursementInputValidationException) ex;
                    assertThat(vex.hasCode("TENANT_ID_NIL_UUID")).isTrue();
                    assertThat(vex.hasCode("LOAN_ID_INVALID_UUID")).isTrue();
                    assertThat(vex.hasCode("IDEMPOTENCY_KEY_WHITESPACE")).isTrue();
                    assertThat(vex.hasCode("AMOUNT_SCALE_EXCEEDED")).isTrue();
                    assertThat(vex.hasCode("CURRENCY_FORMAT")).isTrue();
                    assertThat(vex.hasCode("IBAN_INVALID")).isTrue();
                    assertThat(vex.hasCode("ACTOR_ROLE_UNAUTHORIZED")).isTrue();
                    assertThat(vex.hasCode("CORRELATION_ID_MISSING")).isTrue();
                    assertThat(vex.hasCode("VALUE_DATE_TOO_OLD")).isTrue();
                    assertThat(vex.hasCode("EXPECTED_VERSION_NEGATIVE")).isTrue();
                    assertThat(vex.violations()).hasSizeGreaterThanOrEqualTo(10);
                });

        // Scientific notation, policy cap, disallowed currency, and future value date
        assertThatThrownBy(() -> service.validateAndDisburse(new RawDisbursementCommand(
                TENANT_A.toString(), loanId.toString(), "idem-elms-186-sci", "1e4",
                "AED", VALID_UAE_IBAN_A, "owner", "corr-186-sci", TODAY, 0L)))
                .isInstanceOf(DisbursementInputValidationException.class)
                .satisfies(ex -> assertThat(((DisbursementInputValidationException) ex).hasCode("AMOUNT_FORMAT")).isTrue());

        assertThatThrownBy(() -> service.validateAndDisburse(new RawDisbursementCommand(
                TENANT_A.toString(), loanId.toString(), "idem-elms-186-zero", "0.00",
                "AED", VALID_UAE_IBAN_A, "owner", "corr-186-zero", TODAY, 0L)))
                .isInstanceOf(DisbursementInputValidationException.class)
                .satisfies(ex -> assertThat(((DisbursementInputValidationException) ex).hasCode("AMOUNT_NOT_POSITIVE")).isTrue());

        assertThatThrownBy(() -> service.validateAndDisburse(new RawDisbursementCommand(
                TENANT_A.toString(), loanId.toString(), "idem-elms-186-cap", "10000000.01",
                "AED", VALID_UAE_IBAN_A, "owner", "corr-186-cap", TODAY, 0L)))
                .isInstanceOf(DisbursementInputValidationException.class)
                .satisfies(ex -> assertThat(((DisbursementInputValidationException) ex).hasCode("AMOUNT_EXCEEDS_POLICY_CAP")).isTrue());

        assertThatThrownBy(() -> service.validateAndDisburse(new RawDisbursementCommand(
                TENANT_A.toString(), loanId.toString(), "idem-elms-186-ccy", "9500.00",
                "BTC", VALID_UAE_IBAN_A, "owner", "corr-186-ccy", TODAY, 0L)))
                .isInstanceOf(DisbursementInputValidationException.class)
                .satisfies(ex -> assertThat(((DisbursementInputValidationException) ex).hasCode("CURRENCY_NOT_ALLOWED")).isTrue());

        assertThatThrownBy(() -> service.validateAndDisburse(new RawDisbursementCommand(
                TENANT_A.toString(), loanId.toString(), "idem-elms-186-fut", "9500.00",
                "AED", VALID_UAE_IBAN_A, "owner", "corr-186-fut", TODAY.plusDays(60), 0L)))
                .isInstanceOf(DisbursementInputValidationException.class)
                .satisfies(ex -> assertThat(((DisbursementInputValidationException) ex).hasCode("VALUE_DATE_TOO_FAR_FUTURE")).isTrue());

        // Zero state mutation verified
        assertThat(store.findLoan(TENANT_A, loanId)).get().satisfies(loan -> {
            assertThat(loan.disbursed()).isFalse();
            assertThat(loan.version()).isZero();
        });
        assertThat(store.findAuditTrail(TENANT_A, loanId)).isEmpty();
        assertThat(store.findOutboxEvents(TENANT_A)).isEmpty();
    }

    @Test
    void rejectsCrossTenantAccessAndStaleOptimisticLockVersionFailClosed() {
        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        UUID loanId = UUID.randomUUID();
        seedLoan(store, TENANT_A, loanId, new BigDecimal("7200.00"), "AED");

        DisbursementValidationGuardService service = new DisbursementValidationGuardService(store, FIXED_CLOCK);

        assertThatThrownBy(() -> service.validateAndDisburse(new RawDisbursementCommand(
                TENANT_B.toString(),
                loanId.toString(),
                "idem-elms-186-xtenant",
                "7200.00",
                "AED",
                VALID_UAE_IBAN_A,
                "owner",
                "corr-elms-186-xtenant",
                TODAY,
                0L
        )))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("tenant");

        assertThatThrownBy(() -> service.validateAndDisburse(new RawDisbursementCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-186-stale",
                "7200.00",
                "AED",
                VALID_UAE_IBAN_A,
                "owner",
                "corr-elms-186-stale",
                TODAY,
                5L
        )))
                .isInstanceOf(OptimisticLockingFailureException.class);

        assertThat(store.findAuditTrail(TENANT_A, loanId)).isEmpty();
        assertThat(store.findOutboxEvents(TENANT_A)).isEmpty();
        assertThat(store.findOutboxEvents(TENANT_B)).isEmpty();
    }

    @Test
    void flywayValidationMigrationGherkinAndChoreographyRefAreCompliant() throws IOException {
        Path migration = Path.of("lending-runtime/src/main/resources/db/migration/V186__lend_disbursement_input_validation_guards_rls.sql");
        if (!Files.exists(migration)) {
            migration = Path.of("src/main/resources/db/migration/V186__lend_disbursement_input_validation_guards_rls.sql");
        }
        assertThat(migration).exists();
        String sql = Files.readString(migration);
        assertThat(sql).contains("PRIMARY KEY (tenant_id, id)");
        assertThat(sql).contains("UNIQUE (tenant_id, idempotency_key)");
        assertThat(sql).contains("ENABLE ROW LEVEL SECURITY");
        assertThat(sql).contains("FORCE ROW LEVEL SECURITY");
        assertThat(sql).contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid");
        assertThat(sql).contains("trg_disb_validation_rejections_append_only");
        assertThat(sql).contains("CHECK");

        Path feature = Path.of("src/test/resources/features/lend/loan_disbursement_idempotency_guard_followup_5.feature");
        if (!Files.exists(feature)) {
            feature = Path.of("../src/test/resources/features/lend/loan_disbursement_idempotency_guard_followup_5.feature");
        }
        assertThat(feature).exists();
        assertThat(Files.readString(feature)).contains("@ELMS-186");

        Path choreography = Path.of("docs/architecture/README.md");
        if (!Files.exists(choreography)) {
            choreography = Path.of("../docs/architecture/README.md");
        }
        assertThat(choreography).exists();
    }

    private static void seedLoan(
            InMemoryDisbursementAuditStore store,
            UUID tenantId,
            UUID loanId,
            BigDecimal approvedPrincipal,
            String currency
    ) {
        store.seedLoan(new DisbursementAuditLedgerState(
                tenantId,
                loanId,
                approvedPrincipal,
                currency,
                false,
                0L,
                0L,
                DisbursementAuditEntry.GENESIS_HASH
        ));
    }
}
