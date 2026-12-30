package com.loanmanagement.runtime.repayment.validation;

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
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Locked red-first acceptance & unit test suite for ELMS-187:
 * Loan repayment schedule reconciliation and principal-interest balance check: input validation (follow-up 6).
 */
class LoanRepaymentInputValidationLockedTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T18:00:00Z"), ZoneOffset.UTC);
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 30);

    @Test
    void acceptsValidRawRepaymentCommandAtomicallyAndReconcilesSchedule() {
        InMemoryRepaymentAuditStore store = new InMemoryRepaymentAuditStore();
        UUID loanId = UUID.randomUUID();
        seedTwoInstallmentLoan(store, TENANT_A, loanId);

        RepaymentValidationGuardService service = new RepaymentValidationGuardService(store, FIXED_CLOCK);

        ValidatedRepaymentReceipt receipt = service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-187-001",
                "1050.00",
                "1000.00",
                "50.00",
                "AED",
                "DIRECT_DEBIT",
                "owner",
                "corr-elms-187-001",
                TODAY,
                0L
        ));

        assertThat(receipt.replayed()).isFalse();
        assertThat(receipt.paymentChannel()).isEqualTo("DIRECT_DEBIT");
        assertThat(receipt.paymentValueDate()).isEqualTo(TODAY);
        assertThat(receipt.commandFingerprint()).hasSize(64);
        assertThat(receipt.auditReceipt().paymentAmount()).isEqualByComparingTo("1050.00");
        assertThat(receipt.auditReceipt().interestApplied()).isEqualByComparingTo("50.00");
        assertThat(receipt.auditReceipt().principalApplied()).isEqualByComparingTo("1000.00");
        assertThat(receipt.auditReceipt().remainingPrincipalAfter()).isEqualByComparingTo("1000.00");
        assertThat(receipt.auditReceipt().remainingInterestAfter()).isEqualByComparingTo("50.00");
        assertThat(receipt.auditReceipt().auditEntry().sequenceNumber()).isEqualTo(1L);
        assertThat(receipt.auditReceipt().auditEntry().transitionType())
                .isEqualTo(RepaymentAuditTransitionType.REPAYMENT_APPLIED);
        assertThat(receipt.auditReceipt().auditEntry().outcome()).isEqualTo(RepaymentAuditOutcomeStatus.ACCEPTED);
        assertThat(receipt.auditReceipt().outboxEvent().eventType()).isEqualTo(RepaymentAuditOutboxEvent.EVENT_TYPE);

        RepaymentAuditVerificationReport report = service.verifyRepaymentReconciliation(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.scheduleBalanced()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
    }

    @Test
    void duplicateIdempotencyKeyReturnsOriginalReceiptWithoutDoubleAllocation() {
        InMemoryRepaymentAuditStore store = new InMemoryRepaymentAuditStore();
        UUID loanId = UUID.randomUUID();
        seedTwoInstallmentLoan(store, TENANT_A, loanId);

        RepaymentValidationGuardService service = new RepaymentValidationGuardService(store, FIXED_CLOCK);
        RawRepaymentCommand command = new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-187-replay-001",
                "1050.00",
                null,
                null,
                "AED",
                "BANK_TRANSFER",
                "repayment-service",
                "corr-elms-187-replay-001",
                TODAY,
                0L
        );

        ValidatedRepaymentReceipt first = service.validateAndApplyRepayment(command);
        ValidatedRepaymentReceipt replay = service.validateAndApplyRepayment(command);

        assertThat(first.replayed()).isFalse();
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.auditReceipt().repaymentId()).isEqualTo(first.auditReceipt().repaymentId());
        assertThat(replay.commandFingerprint()).isEqualTo(first.commandFingerprint());
        assertThat(replay.auditReceipt().auditEntry().sequenceNumber()).isEqualTo(2L);
        assertThat(replay.auditReceipt().auditEntry().transitionType())
                .isEqualTo(RepaymentAuditTransitionType.REPAYMENT_REPLAYED);
        assertThat(replay.auditReceipt().auditEntry().previousHash())
                .isEqualTo(first.auditReceipt().auditEntry().entryHash());

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(2);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(2);

        RepaymentAuditVerificationReport report = service.verifyRepaymentReconciliation(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.scheduleBalanced()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.auditedPrincipalPaid()).isEqualByComparingTo("1000.00");
        assertThat(report.auditedInterestPaid()).isEqualByComparingTo("50.00");
    }

    @Test
    void rejectsTamperedChannelOrValueDateOnSameIdempotencyKeyFailClosed() {
        InMemoryRepaymentAuditStore store = new InMemoryRepaymentAuditStore();
        UUID loanId = UUID.randomUUID();
        seedTwoInstallmentLoan(store, TENANT_A, loanId);

        RepaymentValidationGuardService service = new RepaymentValidationGuardService(store, FIXED_CLOCK);
        service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-187-conflict",
                "1050.00",
                "1000.00",
                "50.00",
                "AED",
                "DIRECT_DEBIT",
                "owner",
                "corr-elms-187-legit",
                TODAY,
                0L
        ));

        // Same idempotency key + same amount/currency/role, but tampered payment channel
        assertThatThrownBy(() -> service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-187-conflict",
                "1050.00",
                "1000.00",
                "50.00",
                "AED",
                "CARD_AUTOPAY",
                "owner",
                "corr-elms-187-tampered-channel",
                TODAY,
                0L
        )))
                .isInstanceOf(RepaymentAuditConflictException.class)
                .hasMessageContaining("idem-elms-187-conflict");

        // Same idempotency key + tampered payment value date
        assertThatThrownBy(() -> service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-187-conflict",
                "1050.00",
                "1000.00",
                "50.00",
                "AED",
                "DIRECT_DEBIT",
                "owner",
                "corr-elms-187-tampered-date",
                TODAY.plusDays(1),
                0L
        )))
                .isInstanceOf(RepaymentAuditConflictException.class)
                .hasMessageContaining("idem-elms-187-conflict");

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);
        RepaymentAuditVerificationReport report = service.verifyRepaymentReconciliation(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.scheduleBalanced()).isTrue();
        assertThat(report.reconciled()).isTrue();
    }

    @Test
    void rejectsMalformedInputsSplitMismatchAndOverpaymentFailClosedWithZeroMutation() {
        InMemoryRepaymentAuditStore store = new InMemoryRepaymentAuditStore();
        UUID loanId = UUID.randomUUID();
        seedTwoInstallmentLoan(store, TENANT_A, loanId);

        RepaymentValidationGuardService service = new RepaymentValidationGuardService(store, FIXED_CLOCK);

        // Multi-violation malformed payload
        RawRepaymentCommand malformed = new RawRepaymentCommand(
                "00000000-0000-0000-0000-000000000000",
                "not-a-uuid",
                " idem-bad\r\n ",
                "1050.005",
                "-10.00",
                "50.005",
                "aed",
                "CRYPTO_WIRE",
                "super-admin",
                " ",
                TODAY.minusDays(10),
                -1L
        );

        assertThatThrownBy(() -> service.validateAndApplyRepayment(malformed))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> {
                    RepaymentInputValidationException vex = (RepaymentInputValidationException) ex;
                    assertThat(vex.hasCode("TENANT_ID_NIL_UUID")).isTrue();
                    assertThat(vex.hasCode("LOAN_ID_INVALID_UUID")).isTrue();
                    assertThat(vex.hasCode("IDEMPOTENCY_KEY_WHITESPACE")).isTrue();
                    assertThat(vex.hasCode("AMOUNT_SCALE_EXCEEDED")).isTrue();
                    assertThat(vex.hasCode("SPLIT_PRINCIPAL_NEGATIVE")).isTrue();
                    assertThat(vex.hasCode("SPLIT_INTEREST_SCALE_EXCEEDED")).isTrue();
                    assertThat(vex.hasCode("CURRENCY_FORMAT")).isTrue();
                    assertThat(vex.hasCode("PAYMENT_CHANNEL_NOT_ALLOWED")).isTrue();
                    assertThat(vex.hasCode("ACTOR_ROLE_UNAUTHORIZED")).isTrue();
                    assertThat(vex.hasCode("CORRELATION_ID_MISSING")).isTrue();
                    assertThat(vex.hasCode("VALUE_DATE_TOO_OLD")).isTrue();
                    assertThat(vex.hasCode("EXPECTED_VERSION_NEGATIVE")).isTrue();
                    assertThat(vex.violations()).hasSizeGreaterThanOrEqualTo(12);
                });

        // Principal + interest split sum mismatch against paymentAmount
        assertThatThrownBy(() -> service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(), loanId.toString(), "idem-elms-187-split", "1050.00",
                "900.00", "50.00", "AED", "DIRECT_DEBIT", "owner", "corr-187-split", TODAY, 0L)))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> assertThat(((RepaymentInputValidationException) ex).hasCode("SPLIT_SUM_MISMATCH")).isTrue());

        // Incomplete split pair (only principal provided without interest)
        assertThatThrownBy(() -> service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(), loanId.toString(), "idem-elms-187-half", "1050.00",
                "1000.00", null, "AED", "DIRECT_DEBIT", "owner", "corr-187-half", TODAY, 0L)))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> assertThat(((RepaymentInputValidationException) ex).hasCode("SPLIT_PAIR_INCOMPLETE")).isTrue());

        // Scientific notation, zero amount, policy cap, disallowed currency, future value date
        assertThatThrownBy(() -> service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(), loanId.toString(), "idem-elms-187-sci", "1e3",
                null, null, "AED", "DIRECT_DEBIT", "owner", "corr-187-sci", TODAY, 0L)))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> assertThat(((RepaymentInputValidationException) ex).hasCode("AMOUNT_FORMAT")).isTrue());

        assertThatThrownBy(() -> service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(), loanId.toString(), "idem-elms-187-zero", "0.00",
                null, null, "AED", "DIRECT_DEBIT", "owner", "corr-187-zero", TODAY, 0L)))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> assertThat(((RepaymentInputValidationException) ex).hasCode("AMOUNT_NOT_POSITIVE")).isTrue());

        assertThatThrownBy(() -> service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(), loanId.toString(), "idem-elms-187-cap", "10000000.01",
                null, null, "AED", "DIRECT_DEBIT", "owner", "corr-187-cap", TODAY, 0L)))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> assertThat(((RepaymentInputValidationException) ex).hasCode("AMOUNT_EXCEEDS_POLICY_CAP")).isTrue());

        assertThatThrownBy(() -> service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(), loanId.toString(), "idem-elms-187-ccy", "1050.00",
                null, null, "BTC", "DIRECT_DEBIT", "owner", "corr-187-ccy", TODAY, 0L)))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> assertThat(((RepaymentInputValidationException) ex).hasCode("CURRENCY_NOT_ALLOWED")).isTrue());

        assertThatThrownBy(() -> service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(), loanId.toString(), "idem-elms-187-fut", "1050.00",
                null, null, "AED", "DIRECT_DEBIT", "owner", "corr-187-fut", TODAY.plusDays(60), 0L)))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> assertThat(((RepaymentInputValidationException) ex).hasCode("VALUE_DATE_TOO_FAR_FUTURE")).isTrue());

        // Validly formatted overpayment beyond payoff (2100.00) still fails closed at reconciliation guard
        assertThatThrownBy(() -> service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(), loanId.toString(), "idem-elms-187-overpay", "2500.00",
                null, null, "AED", "DIRECT_DEBIT", "owner", "corr-187-overpay", TODAY, 0L)))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("OVERPAYMENT_EXCEEDS_PAYOFF");

        // Zero state mutation verified
        assertThat(store.findLoan(TENANT_A, loanId)).get().satisfies(loan -> {
            assertThat(loan.remainingPrincipal()).isEqualByComparingTo("2000.00");
            assertThat(loan.totalPrincipalPaid()).isEqualByComparingTo("0.00");
            assertThat(loan.totalInterestPaid()).isEqualByComparingTo("0.00");
            assertThat(loan.version()).isZero();
        });
        assertThat(store.findAuditTrail(TENANT_A, loanId)).isEmpty();
        assertThat(store.findOutboxEvents(TENANT_A)).isEmpty();
    }

    @Test
    void rejectsCrossTenantAccessAndStaleOptimisticLockVersionFailClosed() {
        InMemoryRepaymentAuditStore store = new InMemoryRepaymentAuditStore();
        UUID loanId = UUID.randomUUID();
        seedTwoInstallmentLoan(store, TENANT_A, loanId);

        RepaymentValidationGuardService service = new RepaymentValidationGuardService(store, FIXED_CLOCK);

        assertThatThrownBy(() -> service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_B.toString(),
                loanId.toString(),
                "idem-elms-187-xtenant",
                "1050.00",
                null,
                null,
                "AED",
                "DIRECT_DEBIT",
                "owner",
                "corr-elms-187-xtenant",
                TODAY,
                0L
        )))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("tenant");

        assertThatThrownBy(() -> service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-187-stale",
                "1050.00",
                null,
                null,
                "AED",
                "DIRECT_DEBIT",
                "owner",
                "corr-elms-187-stale",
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
        Path migration = Path.of("lending-runtime/src/main/resources/db/migration/V187__lend_repayment_input_validation_guards_rls.sql");
        if (!Files.exists(migration)) {
            migration = Path.of("src/main/resources/db/migration/V187__lend_repayment_input_validation_guards_rls.sql");
        }
        assertThat(migration).exists();
        String sql = Files.readString(migration);
        assertThat(sql).contains("PRIMARY KEY (tenant_id, id)");
        assertThat(sql).contains("UNIQUE (tenant_id, idempotency_key)");
        assertThat(sql).contains("ENABLE ROW LEVEL SECURITY");
        assertThat(sql).contains("FORCE ROW LEVEL SECURITY");
        assertThat(sql).contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid");
        assertThat(sql).contains("trg_repayment_validation_rejections_append_only");
        assertThat(sql).contains("CHECK");

        Path feature = Path.of("src/test/resources/features/lend/loan_repayment_schedule_reconciliation_guard_followup_6.feature");
        if (!Files.exists(feature)) {
            feature = Path.of("../src/test/resources/features/lend/loan_repayment_schedule_reconciliation_guard_followup_6.feature");
        }
        assertThat(feature).exists();
        assertThat(Files.readString(feature)).contains("@ELMS-187");

        Path choreography = Path.of("docs/architecture/README.md");
        if (!Files.exists(choreography)) {
            choreography = Path.of("../docs/architecture/README.md");
        }
        assertThat(choreography).exists();
    }

    private static void seedTwoInstallmentLoan(
            InMemoryRepaymentAuditStore store,
            UUID tenantId,
            UUID loanId
    ) {
        store.seedLoan(new RepaymentAuditLedgerState(
                tenantId,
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
