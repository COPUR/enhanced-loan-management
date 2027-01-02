package com.loanmanagement.runtime.repayment.validation;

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
 * Locked red-first acceptance & unit test suite for ELMS-202:
 * Loan repayment schedule reconciliation and principal-interest balance check: input validation (follow-up 18).
 */
class LoanRepaymentReconciliationInputValidationLockedTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2027-01-02T11:30:00Z"), ZoneOffset.UTC);
    private static final LocalDate TODAY = LocalDate.of(2027, 1, 2);

    @Test
    void acceptsValidRawRepaymentCommandAtomicallyAndReconcilesPrincipalInterestBalance() {
        InMemoryRepaymentAuditStore store = new InMemoryRepaymentAuditStore();
        UUID loanId = UUID.randomUUID();
        seedStandardLoan(store, TENANT_A, loanId);

        RepaymentValidationGuardService service = new RepaymentValidationGuardService(store, FIXED_CLOCK);

        ValidatedRepaymentReceipt receipt = service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-202-001",
                "4300.00",
                "AED",
                "BANK_TRANSFER",
                "PAYER-REF-202-001",
                "owner",
                "corr-elms-202-001",
                TODAY,
                0L
        ));

        assertThat(receipt.replayed()).isFalse();
        assertThat(receipt.paymentChannel()).isEqualTo("BANK_TRANSFER");
        assertThat(receipt.payerReference()).isEqualTo("PAYER-REF-202-001");
        assertThat(receipt.valueDate()).isEqualTo(TODAY);
        assertThat(receipt.commandFingerprint()).hasSize(64);
        assertThat(receipt.auditReceipt().paymentAmount()).isEqualByComparingTo("4300.00");
        assertThat(receipt.auditReceipt().interestApplied()).isEqualByComparingTo("300.00");
        assertThat(receipt.auditReceipt().principalApplied()).isEqualByComparingTo("4000.00");
        assertThat(receipt.auditReceipt().remainingPrincipalAfter()).isEqualByComparingTo("8000.00");
        assertThat(receipt.auditReceipt().remainingInterestAfter()).isEqualByComparingTo("300.00");
        assertThat(receipt.auditReceipt().auditEntry().sequenceNumber()).isEqualTo(1L);
        assertThat(receipt.auditReceipt().auditEntry().transitionType())
                .isEqualTo(RepaymentAuditTransitionType.REPAYMENT_APPLIED);
        assertThat(receipt.auditReceipt().auditEntry().outcome()).isEqualTo(RepaymentAuditOutcomeStatus.ACCEPTED);
        assertThat(receipt.auditReceipt().outboxEvent().eventType()).isEqualTo(RepaymentAuditOutboxEvent.EVENT_TYPE);

        RepaymentAuditVerificationReport report = service.verifyRepaymentReconciliation(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
    }

    @Test
    void duplicateIdempotencyKeyReturnsOriginalReceiptWithoutDoubleAllocation() {
        InMemoryRepaymentAuditStore store = new InMemoryRepaymentAuditStore();
        UUID loanId = UUID.randomUUID();
        seedStandardLoan(store, TENANT_A, loanId);

        RepaymentValidationGuardService service = new RepaymentValidationGuardService(store, FIXED_CLOCK);
        RawRepaymentCommand command = new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-202-replay-001",
                "4300.00",
                "AED",
                "DIRECT_DEBIT",
                "PAYER-REF-202-REPLAY",
                "repayment-service",
                "corr-elms-202-replay-001",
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
        assertThat(report.reconciled()).isTrue();
        assertThat(report.auditedPrincipalPaid()).isEqualByComparingTo("4000.00");
        assertThat(report.auditedInterestPaid()).isEqualByComparingTo("300.00");
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
    }

    @Test
    void rejectsMalformedInputsInSinglePassFailClosedWithZeroStateCorruption() {
        InMemoryRepaymentAuditStore store = new InMemoryRepaymentAuditStore();
        UUID loanId = UUID.randomUUID();
        seedStandardLoan(store, TENANT_A, loanId);

        RepaymentValidationGuardService service = new RepaymentValidationGuardService(store, FIXED_CLOCK);

        RawRepaymentCommand malformed = new RawRepaymentCommand(
                "00000000-0000-0000-0000-000000000000",
                "not-a-uuid",
                " bad key ",
                "123.456",
                "aed",
                "CRYPTO_CASH",
                "bad ref; DROP TABLE",
                "superuser",
                "ab",
                TODAY.minusDays(5),
                -2L
        );

        assertThatThrownBy(() -> service.validateAndApplyRepayment(malformed))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> {
                    RepaymentInputValidationException vex = (RepaymentInputValidationException) ex;
                    assertThat(vex.hasCode("TENANT_ID_NIL_UUID")).isTrue();
                    assertThat(vex.hasCode("LOAN_ID_INVALID_UUID")).isTrue();
                    assertThat(vex.hasCode("IDEMPOTENCY_KEY_WHITESPACE")).isTrue();
                    assertThat(vex.hasCode("AMOUNT_SCALE_EXCEEDED")).isTrue();
                    assertThat(vex.hasCode("CURRENCY_FORMAT")).isTrue();
                    assertThat(vex.hasCode("PAYMENT_CHANNEL_NOT_ALLOWED")).isTrue();
                    assertThat(vex.hasCode("PAYER_REFERENCE_WHITESPACE")).isTrue();
                    assertThat(vex.hasCode("ACTOR_ROLE_UNAUTHORIZED")).isTrue();
                    assertThat(vex.hasCode("CORRELATION_ID_LENGTH")).isTrue();
                    assertThat(vex.hasCode("VALUE_DATE_TOO_OLD")).isTrue();
                    assertThat(vex.hasCode("EXPECTED_VERSION_NEGATIVE")).isTrue();
                });

        assertThat(store.findAuditTrail(TENANT_A, loanId)).isEmpty();
        assertThat(store.findOutboxEvents(TENANT_A)).isEmpty();
        RepaymentAuditLedgerState untouched = store.findLoan(TENANT_A, loanId).orElseThrow();
        assertThat(untouched.remainingPrincipal()).isEqualByComparingTo("12000.00");
        assertThat(untouched.version()).isEqualTo(0L);
    }

    @Test
    void rejectsTamperedChannelPayerRefOrValueDateOnSameIdempotencyKeyFailClosed() {
        InMemoryRepaymentAuditStore store = new InMemoryRepaymentAuditStore();
        UUID loanId = UUID.randomUUID();
        seedStandardLoan(store, TENANT_A, loanId);

        RepaymentValidationGuardService service = new RepaymentValidationGuardService(store, FIXED_CLOCK);

        service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-202-conflict-001",
                "4300.00",
                "AED",
                "BANK_TRANSFER",
                "PAYER-REF-202-ORIG",
                "owner",
                "corr-elms-202-orig",
                TODAY,
                0L
        ));

        RawRepaymentCommand tamperedChannel = new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-202-conflict-001",
                "4300.00",
                "AED",
                "WALLET",
                "PAYER-REF-202-ORIG",
                "owner",
                "corr-elms-202-tampered-1",
                TODAY,
                0L
        );

        RawRepaymentCommand tamperedPayerRef = new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-202-conflict-001",
                "4300.00",
                "AED",
                "BANK_TRANSFER",
                "PAYER-REF-202-OTHER",
                "owner",
                "corr-elms-202-tampered-2",
                TODAY,
                0L
        );

        RawRepaymentCommand tamperedDate = new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-202-conflict-001",
                "4300.00",
                "AED",
                "BANK_TRANSFER",
                "PAYER-REF-202-ORIG",
                "owner",
                "corr-elms-202-tampered-3",
                TODAY.plusDays(1),
                0L
        );

        assertThatThrownBy(() -> service.validateAndApplyRepayment(tamperedChannel))
                .isInstanceOf(RepaymentAuditConflictException.class)
                .hasMessageContaining("idem-elms-202-conflict-001");
        assertThatThrownBy(() -> service.validateAndApplyRepayment(tamperedPayerRef))
                .isInstanceOf(RepaymentAuditConflictException.class)
                .hasMessageContaining("idem-elms-202-conflict-001");
        assertThatThrownBy(() -> service.validateAndApplyRepayment(tamperedDate))
                .isInstanceOf(RepaymentAuditConflictException.class)
                .hasMessageContaining("idem-elms-202-conflict-001");

        assertThat(store.findAuditTrail(TENANT_A, loanId)).hasSize(1);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);
        RepaymentAuditVerificationReport report = service.verifyRepaymentReconciliation(TENANT_A, loanId);
        assertThat(report.chainIntact()).isTrue();
        assertThat(report.reconciled()).isTrue();
        assertThat(report.principalVariance()).isEqualByComparingTo("0.00");
        assertThat(report.interestVariance()).isEqualByComparingTo("0.00");
    }

    @Test
    void rejectsOverpaymentStaleVersionAndCrossTenantAccessFailClosed() {
        InMemoryRepaymentAuditStore store = new InMemoryRepaymentAuditStore();
        UUID loanId = UUID.randomUUID();
        seedStandardLoan(store, TENANT_A, loanId);

        RepaymentValidationGuardService service = new RepaymentValidationGuardService(store, FIXED_CLOCK);

        // Overpayment beyond total payoff (12000.00 principal + 600.00 interest = 12600.00)
        assertThatThrownBy(() -> service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-202-overpay-001",
                "12600.01",
                "AED",
                "BANK_TRANSFER",
                "PAYER-REF-202-OVER",
                "owner",
                "corr-elms-202-over",
                TODAY,
                0L
        )))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("OVERPAYMENT_EXCEEDS_PAYOFF");

        // Stale optimistic lock version
        assertThatThrownBy(() -> service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-elms-202-stale-001",
                "4300.00",
                "AED",
                "BANK_TRANSFER",
                "PAYER-REF-202-STALE",
                "owner",
                "corr-elms-202-stale",
                TODAY,
                99L
        )))
                .isInstanceOf(OptimisticLockingFailureException.class);

        // Cross-tenant isolation: Tenant B cannot access Tenant A's loan
        assertThatThrownBy(() -> service.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_B.toString(),
                loanId.toString(),
                "idem-elms-202-xtenant-001",
                "4300.00",
                "AED",
                "BANK_TRANSFER",
                "PAYER-REF-202-XTENANT",
                "owner",
                "corr-elms-202-xtenant",
                TODAY,
                0L
        )))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Cross-tenant access denied");

        assertThat(store.findAuditTrail(TENANT_A, loanId)).isEmpty();
        assertThat(store.findOutboxEvents(TENANT_A)).isEmpty();
        assertThat(store.findLoan(TENANT_A, loanId).orElseThrow().remainingPrincipal())
                .isEqualByComparingTo("12000.00");
    }

    @Test
    void migrationV202EnforcesForceRlsCheckConstraintsUniqueIdempotencyAndAppendOnlyRejections() throws IOException {
        Path migration = resolveMigrationPath();
        assertThat(migration).exists();
        String sql = Files.readString(migration);

        assertThat(sql).contains("CREATE TABLE IF NOT EXISTS loan_repayment_validated_commands");
        assertThat(sql).contains("CREATE TABLE IF NOT EXISTS loan_repayment_validation_rejections");
        assertThat(sql).contains("PRIMARY KEY (tenant_id, id)");
        assertThat(sql).contains("UNIQUE (tenant_id, idempotency_key)");
        assertThat(sql).contains("ENABLE ROW LEVEL SECURITY");
        assertThat(sql).contains("FORCE ROW LEVEL SECURITY");
        assertThat(sql).contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid");
        assertThat(sql).contains("trg_repayment_validation_rejections_append_only");
    }

    private static void seedStandardLoan(InMemoryRepaymentAuditStore store, UUID tenantId, UUID loanId) {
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
                tenantId,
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

    private static Path resolveMigrationPath() {
        String rel = "lending-runtime/src/main/resources/db/migration/"
                + "V202__lend_repayment_reconciliation_input_validation_guards_rls.sql";
        for (Path base : List.of(Path.of("."), Path.of(".."), Path.of("../.."))) {
            Path candidate = base.resolve(rel).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        return Path.of(rel);
    }
}
