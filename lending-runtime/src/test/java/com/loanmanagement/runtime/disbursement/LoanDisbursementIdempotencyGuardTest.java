package com.loanmanagement.runtime.disbursement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;

/**
 * Locked RED-first verification suite for ELMS-160:
 * Loan disbursement idempotency guard and ledger reconciliation.
 */
class LoanDisbursementIdempotencyGuardTest {

    private static final Instant FIXED_NOW = Instant.parse("2026-12-30T12:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    private InMemoryLoanDisbursementStore store;
    private LoanDisbursementIdempotencyService service;
    private UUID tenantA;
    private UUID tenantB;
    private UUID loanId;

    @BeforeEach
    void setUp() {
        store = new InMemoryLoanDisbursementStore();
        service = new LoanDisbursementIdempotencyService(store, FIXED_CLOCK);
        tenantA = UUID.fromString("11111111-1111-1111-1111-111111111160");
        tenantB = UUID.fromString("22222222-2222-2222-2222-222222222260");
        loanId = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaa160");
        store.saveLoan(new LoanDisbursementAccountRecord(
                tenantA,
                loanId,
                "ACCT-BORROWER-160",
                "USD",
                new BigDecimal("25000.00"),
                BigDecimal.ZERO.setScale(2),
                LoanDisbursementStatus.APPROVED,
                0L,
                FIXED_NOW));
    }

    @Test
    void approvedLoanDisbursesOnceWithBalancedDoubleEntryLedgerAndOutbox() {
        DisbursementRequest request = new DisbursementRequest(
                tenantA,
                loanId,
                "idem-disb-160-001",
                "ACCT-BORROWER-160",
                new BigDecimal("25000.00"),
                "USD",
                0L,
                FIXED_NOW);

        DisbursementReceipt receipt = service.disburse(request);

        assertThat(receipt.idempotentReplay()).isFalse();
        assertThat(receipt.disbursedAmount()).isEqualByComparingTo("25000.00");
        assertThat(receipt.currency()).isEqualTo("USD");
        assertThat(receipt.statusAfter()).isEqualTo(LoanDisbursementStatus.DISBURSED);
        assertThat(receipt.versionAfter()).isEqualTo(1L);
        assertThat(receipt.ledgerPostings()).hasSize(2);
        assertThat(receipt.reconciliationReport().balanced()).isTrue();
        assertThat(receipt.reconciliationReport().totalDebits()).isEqualByComparingTo("25000.00");
        assertThat(receipt.reconciliationReport().totalCredits()).isEqualByComparingTo("25000.00");
        assertThat(receipt.reconciliationReport().netDrift()).isEqualByComparingTo("0.00");

        LoanDisbursementAccountRecord persisted = store.findLoan(tenantA, loanId).orElseThrow();
        assertThat(persisted.status()).isEqualTo(LoanDisbursementStatus.DISBURSED);
        assertThat(persisted.disbursedAmount()).isEqualByComparingTo("25000.00");
        assertThat(persisted.version()).isEqualTo(1L);

        List<DoubleEntryLedgerPosting> postings = store.listLedgerPostings(tenantA, loanId);
        assertThat(postings).hasSize(2);
        assertThat(postings).extracting(DoubleEntryLedgerPosting::side)
                .containsExactlyInAnyOrder(LedgerEntrySide.DEBIT, LedgerEntrySide.CREDIT);

        List<DisbursementOutboxEvent> outbox = store.listOutbox(tenantA);
        assertThat(outbox).hasSize(1);
        assertThat(outbox.get(0).eventId()).isEqualTo(receipt.outboxEventId());
        assertThat(outbox.get(0).eventType())
                .isEqualTo(DisbursementOutboxEvent.EVENT_TYPE_DISBURSEMENT_RECONCILED);
        assertThat(outbox.get(0).payloadJson()).contains("\"disbursedAmount\":\"25000.00\"");
        assertThat(outbox.get(0).payloadJson()).contains("\"statusAfter\":\"DISBURSED\"");
    }

    @Test
    void duplicateIdempotencyKeyReturnsOriginalReceiptWithoutDoublePayout() {
        DisbursementRequest request = new DisbursementRequest(
                tenantA,
                loanId,
                "idem-disb-160-replay",
                "ACCT-BORROWER-160",
                new BigDecimal("25000.00"),
                "USD",
                0L,
                FIXED_NOW);

        DisbursementReceipt first = service.disburse(request);
        DisbursementReceipt replay = service.disburse(request);

        assertThat(first.idempotentReplay()).isFalse();
        assertThat(replay.idempotentReplay()).isTrue();
        assertThat(replay.outboxEventId()).isEqualTo(first.outboxEventId());
        assertThat(replay.disbursedAmount()).isEqualByComparingTo("25000.00");
        assertThat(replay.versionAfter()).isEqualTo(1L);

        assertThat(store.listLedgerPostings(tenantA, loanId)).hasSize(2);
        assertThat(store.listOutbox(tenantA)).hasSize(1);
    }

    @Test
    void conflictingIdempotencyPayloadFailsClosedWithoutMutatingState() {
        DisbursementRequest original = new DisbursementRequest(
                tenantA,
                loanId,
                "idem-disb-160-conflict",
                "ACCT-BORROWER-160",
                new BigDecimal("25000.00"),
                "USD",
                0L,
                FIXED_NOW);
        service.disburse(original);

        DisbursementRequest conflicting = new DisbursementRequest(
                tenantA,
                loanId,
                "idem-disb-160-conflict",
                "ACCT-BORROWER-999",
                new BigDecimal("25000.00"),
                "USD",
                0L,
                FIXED_NOW);

        assertThatThrownBy(() -> service.disburse(conflicting))
                .isInstanceOf(DisbursementGuardException.class)
                .extracting(ex -> ((DisbursementGuardException) ex).reasonCode())
                .isEqualTo("IDEMPOTENCY_PAYLOAD_CONFLICT");

        assertThat(store.listLedgerPostings(tenantA, loanId)).hasSize(2);
        assertThat(store.listOutbox(tenantA)).hasSize(1);
    }

    @Test
    void secondDisbursementWithNewKeyOrWrongStatusOrAmountMismatchFailsClosed() {
        service.disburse(new DisbursementRequest(
                tenantA, loanId, "idem-160-first", "ACCT-BORROWER-160",
                new BigDecimal("25000.00"), "USD", 0L, FIXED_NOW));

        assertThatThrownBy(() -> service.disburse(new DisbursementRequest(
                tenantA, loanId, "idem-160-second-new-key", "ACCT-BORROWER-160",
                new BigDecimal("25000.00"), "USD", 1L, FIXED_NOW)))
                .isInstanceOf(DisbursementGuardException.class)
                .extracting(ex -> ((DisbursementGuardException) ex).reasonCode())
                .isEqualTo("LOAN_ALREADY_DISBURSED");

        UUID cancelledLoanId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbb160");
        store.saveLoan(new LoanDisbursementAccountRecord(
                tenantA, cancelledLoanId, "ACCT-CANCELLED", "USD",
                new BigDecimal("10000.00"), BigDecimal.ZERO.setScale(2),
                LoanDisbursementStatus.CANCELLED, 0L, FIXED_NOW));

        assertThatThrownBy(() -> service.disburse(new DisbursementRequest(
                tenantA, cancelledLoanId, "idem-160-cancel", "ACCT-CANCELLED",
                new BigDecimal("10000.00"), "USD", 0L, FIXED_NOW)))
                .isInstanceOf(DisbursementGuardException.class)
                .extracting(ex -> ((DisbursementGuardException) ex).reasonCode())
                .isEqualTo("LOAN_NOT_APPROVED");

        UUID mismatchLoanId = UUID.fromString("cccccccc-cccc-cccc-cccc-ccccccccc160");
        store.saveLoan(new LoanDisbursementAccountRecord(
                tenantA, mismatchLoanId, "ACCT-MISMATCH", "USD",
                new BigDecimal("10000.00"), BigDecimal.ZERO.setScale(2),
                LoanDisbursementStatus.APPROVED, 0L, FIXED_NOW));

        assertThatThrownBy(() -> service.disburse(new DisbursementRequest(
                tenantA, mismatchLoanId, "idem-160-mismatch-amt", "ACCT-MISMATCH",
                new BigDecimal("10000.01"), "USD", 0L, FIXED_NOW)))
                .isInstanceOf(DisbursementGuardException.class)
                .extracting(ex -> ((DisbursementGuardException) ex).reasonCode())
                .isEqualTo("PRINCIPAL_AMOUNT_MISMATCH");

        assertThatThrownBy(() -> service.disburse(new DisbursementRequest(
                tenantA, mismatchLoanId, "idem-160-mismatch-acct", "ACCT-WRONG",
                new BigDecimal("10000.00"), "USD", 0L, FIXED_NOW)))
                .isInstanceOf(DisbursementGuardException.class)
                .extracting(ex -> ((DisbursementGuardException) ex).reasonCode())
                .isEqualTo("BORROWER_ACCOUNT_MISMATCH");

        assertThat(store.listLedgerPostings(tenantA, mismatchLoanId)).isEmpty();
    }

    @Test
    void ledgerReconciliationDetectsDebitCreditDriftAndPrincipalMismatch() {
        DoubleEntryLedgerPosting debit = new DoubleEntryLedgerPosting(
                UUID.randomUUID(), tenantA, loanId, "k1",
                "GL-LOAN-RECEIVABLE", LedgerEntrySide.DEBIT,
                new BigDecimal("25000.00"), "USD", FIXED_NOW);
        DoubleEntryLedgerPosting shortCredit = new DoubleEntryLedgerPosting(
                UUID.randomUUID(), tenantA, loanId, "k1",
                "ACCT-BORROWER-160", LedgerEntrySide.CREDIT,
                new BigDecimal("24900.00"), "USD", FIXED_NOW);

        DisbursementReconciliationReport driftReport = service.reconcileLedger(
                tenantA, loanId, new BigDecimal("25000.00"), List.of(debit, shortCredit));
        assertThat(driftReport.balanced()).isFalse();
        assertThat(driftReport.netDrift()).isEqualByComparingTo("100.00");
        assertThat(driftReport.diagnosticMessage()).contains("Double-entry imbalance");

        DoubleEntryLedgerPosting matchingWrongDebit = new DoubleEntryLedgerPosting(
                UUID.randomUUID(), tenantA, loanId, "k2",
                "GL-LOAN-RECEIVABLE", LedgerEntrySide.DEBIT,
                new BigDecimal("20000.00"), "USD", FIXED_NOW);
        DoubleEntryLedgerPosting matchingWrongCredit = new DoubleEntryLedgerPosting(
                UUID.randomUUID(), tenantA, loanId, "k2",
                "ACCT-BORROWER-160", LedgerEntrySide.CREDIT,
                new BigDecimal("20000.00"), "USD", FIXED_NOW);

        DisbursementReconciliationReport principalDrift = service.reconcileLedger(
                tenantA, loanId, new BigDecimal("25000.00"), List.of(matchingWrongDebit, matchingWrongCredit));
        assertThat(principalDrift.balanced()).isFalse();
        assertThat(principalDrift.netDrift()).isEqualByComparingTo("-5000.00");
        assertThat(principalDrift.diagnosticMessage()).contains("does not match approved principal");
    }

    @Test
    void enforcesValidationCurrencyOptimisticLockingAndTenantIsolation() {
        assertThatThrownBy(() -> new DisbursementRequest(
                tenantA, loanId, " ", "ACCT-BORROWER-160",
                new BigDecimal("25000.00"), "USD", 0L, FIXED_NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementRequest(
                tenantA, loanId, "idem-neg", "ACCT-BORROWER-160",
                BigDecimal.ZERO, "USD", 0L, FIXED_NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementRequest(
                tenantA, loanId, "idem-ver", "ACCT-BORROWER-160",
                new BigDecimal("100.00"), "USD", -1L, FIXED_NOW))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> service.disburse(new DisbursementRequest(
                tenantA, loanId, "idem-eur", "ACCT-BORROWER-160",
                new BigDecimal("25000.00"), "EUR", 0L, FIXED_NOW)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Currency");

        UUID unknownLoan = UUID.fromString("dddddddd-dddd-dddd-dddd-ddddddddd160");
        assertThatThrownBy(() -> service.disburse(new DisbursementRequest(
                tenantA, unknownLoan, "idem-unknown", "ACCT-BORROWER-160",
                new BigDecimal("25000.00"), "USD", 0L, FIXED_NOW)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Loan not found");

        assertThatThrownBy(() -> service.disburse(new DisbursementRequest(
                tenantA, loanId, "idem-stale", "ACCT-BORROWER-160",
                new BigDecimal("25000.00"), "USD", 42L, FIXED_NOW)))
                .isInstanceOf(OptimisticLockingFailureException.class);

        assertThatThrownBy(() -> service.disburse(new DisbursementRequest(
                tenantB, loanId, "idem-cross-tenant", "ACCT-BORROWER-160",
                new BigDecimal("25000.00"), "USD", 0L, FIXED_NOW)))
                .isInstanceOf(SecurityException.class);

        LoanDisbursementIdempotencyService defaultClockService = new LoanDisbursementIdempotencyService(store);
        assertThat(defaultClockService.reconcileLedger(
                tenantA,
                loanId,
                new BigDecimal("100.00"),
                List.of(
                        new DoubleEntryLedgerPosting(UUID.randomUUID(), tenantA, loanId, "k3",
                                "GL-LOAN-RECEIVABLE", LedgerEntrySide.DEBIT, new BigDecimal("100.00"), "USD", FIXED_NOW),
                        new DoubleEntryLedgerPosting(UUID.randomUUID(), tenantA, loanId, "k3",
                                "ACCT-BORROWER-160", LedgerEntrySide.CREDIT, new BigDecimal("100.00"), "USD", FIXED_NOW)))
                .balanced()).isTrue();
    }

    @Test
    void verifiesFlywayRlsMigrationAndGherkinChoreographyArtifacts() throws Exception {
        Path root = Path.of("").toAbsolutePath();
        if (root.endsWith("lending-runtime")) {
            root = root.getParent();
        }

        Path sqlPath = root.resolve(
                "lending-runtime/src/main/resources/db/migration/V1__lend_disbursement_idempotency_reconciliation_rls.sql");
        assertThat(Files.exists(sqlPath)).isTrue();
        String sql = Files.readString(sqlPath);
        assertThat(sql).contains("ENABLE ROW LEVEL SECURITY");
        assertThat(sql).contains("FORCE ROW LEVEL SECURITY");
        assertThat(sql).contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid");
        assertThat(sql).contains("CHECK (entry_side IN ('DEBIT', 'CREDIT'))");
        assertThat(sql).contains("evt.ln.loan.disbursement-reconciled.v1");

        Path featurePath = root.resolve(
                "src/test/resources/features/lend/loan_disbursement_idempotency_guard.feature");
        assertThat(Files.exists(featurePath)).isTrue();
        String feature = Files.readString(featurePath);
        assertThat(feature).contains("ELMS-160");
        assertThat(feature).contains("docs/architecture/README.md");

        Path choreographyRef = root.resolve("docs/architecture/README.md");
        assertThat(Files.exists(choreographyRef)).isTrue();
    }
}
