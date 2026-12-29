package com.loanmanagement.runtime.disbursement;

import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Locked red-first acceptance & unit test suite for ELMS-146:
 * Loan disbursement idempotency guard and ledger reconciliation.
 */
class LoanDisbursementIdempotencyGuardTest {

    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-29T23:15:00Z"), ZoneOffset.UTC);

    @Test
    void approvedLoanDisbursesOnceWithBalancedDoubleEntryLedgerAndOutboxEvent() {
        InMemoryLoanDisbursementStore store = new InMemoryLoanDisbursementStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new DisbursementLoanRecord(
                TENANT_A,
                loanId,
                DisbursementStatus.APPROVED,
                new BigDecimal("25000.00"),
                "AED",
                0L
        ));

        LoanDisbursementIdempotencyService service = new LoanDisbursementIdempotencyService(store, FIXED_CLOCK);

        DisbursementReceipt receipt = service.disburse(new DisbursementRequest(
                TENANT_A,
                loanId,
                "idem-elms-146-001",
                new BigDecimal("25000.00"),
                "AED",
                "ACCT-BORROWER-001",
                "ACCT-TREASURY-001",
                0L
        ));

        assertThat(receipt.replayed()).isFalse();
        assertThat(receipt.tenantId()).isEqualTo(TENANT_A);
        assertThat(receipt.loanId()).isEqualTo(loanId);
        assertThat(receipt.idempotencyKey()).isEqualTo("idem-elms-146-001");
        assertThat(receipt.principalAmount()).isEqualByComparingTo("25000.00");
        assertThat(receipt.currency()).isEqualTo("AED");
        assertThat(receipt.newVersion()).isEqualTo(1L);
        assertThat(receipt.outboxEvent().eventType()).isEqualTo("evt.ln.loan.disbursed.v1");
        assertThat(receipt.journalEntries()).hasSize(2);

        DisbursementLoanRecord persisted = store.findLoan(TENANT_A, loanId).orElseThrow();
        assertThat(persisted.status()).isEqualTo(DisbursementStatus.DISBURSED);
        assertThat(persisted.version()).isEqualTo(1L);

        List<DisbursementOutboxEvent> outbox = store.findOutboxEvents(TENANT_A);
        assertThat(outbox).hasSize(1);
        assertThat(outbox.get(0).eventType()).isEqualTo("evt.ln.loan.disbursed.v1");

        LedgerReconciliationReport report = service.reconcileDisbursementLedger(TENANT_A, loanId);
        assertThat(report.reconciled()).isTrue();
        assertThat(report.balanced()).isTrue();
        assertThat(report.totalDebits()).isEqualByComparingTo("25000.00");
        assertThat(report.totalCredits()).isEqualByComparingTo("25000.00");
        assertThat(report.disbursedPrincipal()).isEqualByComparingTo("25000.00");
        assertThat(report.variance()).isEqualByComparingTo("0.00");
        assertThat(report.entryCount()).isEqualTo(2);
    }

    @Test
    void duplicateDisbursementWithSameIdempotencyKeyReturnsOriginalReceiptWithoutDoublePayout() {
        InMemoryLoanDisbursementStore store = new InMemoryLoanDisbursementStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new DisbursementLoanRecord(
                TENANT_A,
                loanId,
                DisbursementStatus.APPROVED,
                new BigDecimal("18000.50"),
                "AED",
                0L
        ));

        LoanDisbursementIdempotencyService service = new LoanDisbursementIdempotencyService(store, FIXED_CLOCK);

        DisbursementRequest request = new DisbursementRequest(
                TENANT_A,
                loanId,
                "idem-elms-146-replay",
                new BigDecimal("18000.50"),
                "AED",
                "ACCT-BORROWER-002",
                "ACCT-TREASURY-001",
                0L
        );

        DisbursementReceipt first = service.disburse(request);
        DisbursementReceipt second = service.disburse(request);

        assertThat(first.replayed()).isFalse();
        assertThat(second.replayed()).isTrue();
        assertThat(second.disbursementId()).isEqualTo(first.disbursementId());
        assertThat(second.journalEntries()).isEqualTo(first.journalEntries());
        assertThat(second.outboxEvent().eventId()).isEqualTo(first.outboxEvent().eventId());

        assertThat(store.findJournalEntries(TENANT_A, loanId)).hasSize(2);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);
        assertThat(store.findLoan(TENANT_A, loanId).orElseThrow().version()).isEqualTo(1L);

        LedgerReconciliationReport report = service.reconcileDisbursementLedger(TENANT_A, loanId);
        assertThat(report.reconciled()).isTrue();
        assertThat(report.variance()).isEqualByComparingTo("0.00");
    }

    @Test
    void rejectsIdempotencyKeyReuseWithDifferentPayloadWithoutStateCorruption() {
        InMemoryLoanDisbursementStore store = new InMemoryLoanDisbursementStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new DisbursementLoanRecord(
                TENANT_A,
                loanId,
                DisbursementStatus.APPROVED,
                new BigDecimal("10000.00"),
                "AED",
                0L
        ));

        LoanDisbursementIdempotencyService service = new LoanDisbursementIdempotencyService(store, FIXED_CLOCK);

        service.disburse(new DisbursementRequest(
                TENANT_A,
                loanId,
                "idem-elms-146-conflict",
                new BigDecimal("10000.00"),
                "AED",
                "ACCT-BORROWER-003",
                "ACCT-TREASURY-001",
                0L
        ));

        assertThatThrownBy(() -> service.disburse(new DisbursementRequest(
                TENANT_A,
                loanId,
                "idem-elms-146-conflict",
                new BigDecimal("10000.00"),
                "AED",
                "ACCT-OTHER-999",
                "ACCT-TREASURY-001",
                0L
        )))
                .isInstanceOf(IdempotencyConflictException.class)
                .hasMessageContaining("idem-elms-146-conflict");

        assertThat(store.findJournalEntries(TENANT_A, loanId)).hasSize(2);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);
    }

    @Test
    void rejectsMalformedOrOutOfPolicyRequestsFailClosed() {
        InMemoryLoanDisbursementStore store = new InMemoryLoanDisbursementStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new DisbursementLoanRecord(
                TENANT_A,
                loanId,
                DisbursementStatus.APPROVED,
                new BigDecimal("15000.00"),
                "AED",
                0L
        ));

        LoanDisbursementIdempotencyService service = new LoanDisbursementIdempotencyService(store, FIXED_CLOCK);

        assertThatThrownBy(() -> new DisbursementRequest(
                TENANT_A, loanId, " ", new BigDecimal("15000.00"), "AED", "ACCT-B", "ACCT-T", 0L
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementRequest(
                TENANT_A, loanId, "idem-zero", BigDecimal.ZERO, "AED", "ACCT-B", "ACCT-T", 0L
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementRequest(
                TENANT_A, loanId, "idem-ccy", new BigDecimal("15000.00"), "AE", "ACCT-B", "ACCT-T", 0L
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementRequest(
                TENANT_A, loanId, "idem-b", new BigDecimal("15000.00"), "AED", " ", "ACCT-T", 0L
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementRequest(
                TENANT_A, loanId, "idem-t", new BigDecimal("15000.00"), "AED", "ACCT-B", " ", 0L
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> service.disburse(new DisbursementRequest(
                TENANT_A, loanId, "idem-elms-146-amt", new BigDecimal("16000.00"), "AED", "ACCT-B", "ACCT-T", 0L
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("principal");

        assertThatThrownBy(() -> service.disburse(new DisbursementRequest(
                TENANT_A, loanId, "idem-elms-146-ccy", new BigDecimal("15000.00"), "USD", "ACCT-B", "ACCT-T", 0L
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("currency");

        assertThatThrownBy(() -> service.disburse(new DisbursementRequest(
                TENANT_A, UUID.randomUUID(), "idem-elms-146-missing", new BigDecimal("15000.00"), "AED", "ACCT-B", "ACCT-T", 0L
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not found");

        assertThat(store.findJournalEntries(TENANT_A, loanId)).isEmpty();
        assertThat(store.findOutboxEvents(TENANT_A)).isEmpty();
        assertThat(store.findLoan(TENANT_A, loanId).orElseThrow().status()).isEqualTo(DisbursementStatus.APPROVED);
    }

    @Test
    void rejectsSecondDisbursementWithNewKeyAndStaleVersionAndCrossTenantAccess() {
        InMemoryLoanDisbursementStore store = new InMemoryLoanDisbursementStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new DisbursementLoanRecord(
                TENANT_A,
                loanId,
                DisbursementStatus.APPROVED,
                new BigDecimal("9500.00"),
                "AED",
                0L
        ));

        LoanDisbursementIdempotencyService service = new LoanDisbursementIdempotencyService(store, FIXED_CLOCK);

        // Stale optimistic lock version
        assertThatThrownBy(() -> service.disburse(new DisbursementRequest(
                TENANT_A, loanId, "idem-elms-146-stale", new BigDecimal("9500.00"), "AED", "ACCT-B", "ACCT-T", 99L
        ))).isInstanceOf(OptimisticLockingFailureException.class);

        // Cross-tenant isolation
        assertThatThrownBy(() -> service.disburse(new DisbursementRequest(
                TENANT_B, loanId, "idem-elms-146-xtenant", new BigDecimal("9500.00"), "AED", "ACCT-B", "ACCT-T", 0L
        ))).isInstanceOf(SecurityException.class).hasMessageContaining("tenant");

        assertThatThrownBy(() -> service.reconcileDisbursementLedger(TENANT_B, loanId))
                .isInstanceOf(SecurityException.class).hasMessageContaining("tenant");

        // First valid disbursement
        service.disburse(new DisbursementRequest(
                TENANT_A, loanId, "idem-elms-146-first", new BigDecimal("9500.00"), "AED", "ACCT-B", "ACCT-T", 0L
        ));

        // Second disbursement with a different idempotency key must fail closed
        assertThatThrownBy(() -> service.disburse(new DisbursementRequest(
                TENANT_A, loanId, "idem-elms-146-second", new BigDecimal("9500.00"), "AED", "ACCT-B", "ACCT-T", 1L
        ))).isInstanceOf(IllegalStateException.class).hasMessageContaining("APPROVED");

        assertThat(store.findJournalEntries(TENANT_A, loanId)).hasSize(2);
        assertThat(store.findOutboxEvents(TENANT_A)).hasSize(1);
    }

    @Test
    void reconciliationDetectsUnbalancedLedgerDiscrepancy() {
        InMemoryLoanDisbursementStore store = new InMemoryLoanDisbursementStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new DisbursementLoanRecord(
                TENANT_A,
                loanId,
                DisbursementStatus.DISBURSED,
                new BigDecimal("5000.00"),
                "AED",
                1L
        ));
        store.seedJournalEntry(new LedgerJournalEntry(
                UUID.randomUUID(),
                TENANT_A,
                loanId,
                LedgerEntrySide.DEBIT,
                "ACCT-TREASURY-001",
                new BigDecimal("5000.00"),
                "AED",
                Instant.now(FIXED_CLOCK)
        ));
        store.seedJournalEntry(new LedgerJournalEntry(
                UUID.randomUUID(),
                TENANT_A,
                loanId,
                LedgerEntrySide.CREDIT,
                "ACCT-BORROWER-008",
                new BigDecimal("4900.00"),
                "AED",
                Instant.now(FIXED_CLOCK)
        ));

        LoanDisbursementIdempotencyService service = new LoanDisbursementIdempotencyService(store, FIXED_CLOCK);
        LedgerReconciliationReport report = service.reconcileDisbursementLedger(TENANT_A, loanId);

        assertThat(report.balanced()).isFalse();
        assertThat(report.reconciled()).isFalse();
        assertThat(report.variance()).isEqualByComparingTo("100.00");
    }

    @Test
    void flywayMigrationFeatureAndChoreographyRefAreCompliant() throws IOException {
        Path migration = Path.of("lending-runtime/src/main/resources/db/migration/V1__lend_disbursement_idempotency_reconciliation_rls.sql");
        if (!Files.exists(migration)) {
            migration = Path.of("src/main/resources/db/migration/V1__lend_disbursement_idempotency_reconciliation_rls.sql");
        }
        assertThat(migration).exists();
        String sql = Files.readString(migration);
        assertThat(sql).contains("PRIMARY KEY (tenant_id, id)");
        assertThat(sql).contains("UNIQUE (tenant_id, idempotency_key)");
        assertThat(sql).contains("ENABLE ROW LEVEL SECURITY");
        assertThat(sql).contains("FORCE ROW LEVEL SECURITY");
        assertThat(sql).contains("NULLIF(current_setting('app.current_tenant', true), '')::uuid");
        assertThat(sql).contains("evt.ln.loan.disbursed.v1");

        Path feature = Path.of("src/test/resources/features/lend/loan_disbursement_idempotency_guard.feature");
        if (!Files.exists(feature)) {
            feature = Path.of("../src/test/resources/features/lend/loan_disbursement_idempotency_guard.feature");
        }
        assertThat(feature).exists();
        assertThat(Files.readString(feature)).contains("ELMS-146");

        Path choreography = Path.of("docs/architecture/README.md");
        if (!Files.exists(choreography)) {
            choreography = Path.of("../docs/architecture/README.md");
        }
        assertThat(choreography).exists();
    }
}
