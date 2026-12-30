package com.loanmanagement.runtime.disbursement;

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real PostgreSQL 17 FORCE RLS verification for V1__lend_disbursement_idempotency_reconciliation_rls.sql
 * plus edge-guard branch coverage across com.loanmanagement.runtime.disbursement.
 */
class LoanDisbursementPostgresRlsAndEdgeTest {

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-29T18:00:00Z"), ZoneOffset.UTC);

    @Test
    void postgres17EnforcesForceRlsAndUniqueIdempotencyAcrossAllFourDisbursementTables() throws Exception {
        String migrationSql = Files.readString(resolveMigrationPath());
        UUID loanId = UUID.randomUUID();
        UUID idemId = UUID.randomUUID();
        UUID debitId = UUID.randomUUID();
        UUID creditId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();

        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))) {
            postgres.start();

            try (Connection conn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                try (Statement st = conn.createStatement()) {
                    st.execute(migrationSql);
                    st.execute("CREATE ROLE elms144_rls_app NOLOGIN NOSUPERUSER NOBYPASSRLS");
                    st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON "
                            + "loan_disbursement_ledger, "
                            + "loan_disbursement_idempotency, "
                            + "loan_disbursement_journal_entries, "
                            + "loan_disbursement_outbox "
                            + "TO elms144_rls_app");
                }

                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms144_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_A + "', true)");
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_disbursement_ledger (tenant_id, id, status, approved_principal, currency, version) "
                                + "VALUES (?::uuid, ?::uuid, 'DISBURSED', 25000.00, 'AED', 1)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, loanId.toString());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_disbursement_idempotency "
                                + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, receipt_json) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-pg-001', ?, '{\"ok\":true}'::jsonb)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, idemId.toString());
                    ps.setString(3, loanId.toString());
                    ps.setString(4, "a".repeat(64));
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                // Duplicate (tenant_id, idempotency_key) must fail UNIQUE constraint inside a savepoint
                var spDup = conn.setSavepoint("dup_idem");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_disbursement_idempotency "
                                    + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, receipt_json) "
                                    + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-pg-001', ?, '{\"ok\":true}'::jsonb)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.setString(3, loanId.toString());
                        ps.setString(4, "b".repeat(64));
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spDup);

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_disbursement_journal_entries "
                                + "(tenant_id, id, loan_id, entry_side, account_code, amount, currency) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, ?, ?, 25000.00, 'AED')")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, debitId.toString());
                    ps.setString(3, loanId.toString());
                    ps.setString(4, "DEBIT");
                    ps.setString(5, "ACCT-TREASURY-001");
                    ps.executeUpdate();

                    ps.setString(2, creditId.toString());
                    ps.setString(4, "CREDIT");
                    ps.setString(5, "ACCT-BORROWER-001");
                    ps.executeUpdate();
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_disbursement_outbox "
                                + "(tenant_id, id, loan_id, event_type, payload) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 'evt.ln.loan.disbursed.v1', '{\"disbursed\":true}'::jsonb)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, outboxId.toString());
                    ps.setString(3, loanId.toString());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                assertThat(countRows(conn, "loan_disbursement_ledger")).isEqualTo(1);
                assertThat(countRows(conn, "loan_disbursement_idempotency")).isEqualTo(1);
                assertThat(countRows(conn, "loan_disbursement_journal_entries")).isEqualTo(2);
                assertThat(countRows(conn, "loan_disbursement_outbox")).isEqualTo(1);
                conn.commit();

                // Tenant B sees 0 rows across all 4 tables and is rejected by WITH CHECK on cross-tenant write
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms144_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_B + "', true)");
                }
                assertThat(countRows(conn, "loan_disbursement_ledger")).isZero();
                assertThat(countRows(conn, "loan_disbursement_idempotency")).isZero();
                assertThat(countRows(conn, "loan_disbursement_journal_entries")).isZero();
                assertThat(countRows(conn, "loan_disbursement_outbox")).isZero();

                var spCross = conn.setSavepoint("cross_tenant_write");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_disbursement_ledger (tenant_id, id, status, approved_principal, currency, version) "
                                    + "VALUES (?::uuid, ?::uuid, 'APPROVED', 1000.00, 'AED', 0)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spCross);
                conn.commit();

                // Unset app.current_tenant fails closed with 0 visible rows across all 4 tables
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms144_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '', true)");
                }
                assertThat(countRows(conn, "loan_disbursement_ledger")).isZero();
                assertThat(countRows(conn, "loan_disbursement_idempotency")).isZero();
                assertThat(countRows(conn, "loan_disbursement_journal_entries")).isZero();
                assertThat(countRows(conn, "loan_disbursement_outbox")).isZero();
                conn.commit();
            }
        }
    }

    @Test
    void validatesDisbursementRequestGuardsMissingLoanReconciliationAndStoreEdgePaths() {
        UUID loanId = UUID.randomUUID();

        // DisbursementRequest validation branches
        assertThatThrownBy(() -> new DisbursementRequest(
                TENANT_A, loanId, null, new BigDecimal("100.00"), "AED", "B-1", "T-1", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementRequest(
                TENANT_A, loanId, "idem-zero", BigDecimal.ZERO, "AED", "B-1", "T-1", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementRequest(
                TENANT_A, loanId, "idem-neg", new BigDecimal("-1.00"), "AED", "B-1", "T-1", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementRequest(
                TENANT_A, loanId, "idem-cur-null", new BigDecimal("100.00"), null, "B-1", "T-1", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementRequest(
                TENANT_A, loanId, "idem-cur-blank", new BigDecimal("100.00"), "   ", "B-1", "T-1", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementRequest(
                TENANT_A, loanId, "idem-cur-len", new BigDecimal("100.00"), "US", "B-1", "T-1", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementRequest(
                TENANT_A, loanId, "idem-borr-null", new BigDecimal("100.00"), "AED", null, "T-1", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementRequest(
                TENANT_A, loanId, "idem-borr-blank", new BigDecimal("100.00"), "AED", " ", "T-1", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementRequest(
                TENANT_A, loanId, "idem-src-null", new BigDecimal("100.00"), "AED", "B-1", null, 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementRequest(
                TENANT_A, loanId, "idem-src-blank", new BigDecimal("100.00"), "AED", "B-1", " ", 0L))
                .isInstanceOf(IllegalArgumentException.class);

        // Missing loan in service disburse & reconcile
        InMemoryLoanDisbursementStore store = new InMemoryLoanDisbursementStore();
        LoanDisbursementIdempotencyService service = new LoanDisbursementIdempotencyService(store, FIXED_CLOCK);
        UUID missingLoanId = UUID.randomUUID();

        assertThatThrownBy(() -> service.disburse(new DisbursementRequest(
                TENANT_A, missingLoanId, "idem-missing", new BigDecimal("100.00"), "AED", "B-1", "T-1", 0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Loan not found");
        assertThatThrownBy(() -> service.reconcileDisbursementLedger(TENANT_A, missingLoanId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Loan not found");

        // Reconcile approved loan before any postings -> balanced=true, reconciled=false
        store.seedLoan(new DisbursementLoanRecord(
                TENANT_A, loanId, DisbursementStatus.APPROVED, new BigDecimal("1000.00"), "AED", 0L));
        LedgerReconciliationReport preReport = service.reconcileDisbursementLedger(TENANT_A, loanId);
        assertThat(preReport.balanced()).isTrue();
        assertThat(preReport.reconciled()).isFalse();
        assertThat(preReport.entryCount()).isZero();

        // Reconcile disbursed loan with balanced entries that do not match expected principal
        UUID mismatchLoan = UUID.randomUUID();
        store.seedLoan(new DisbursementLoanRecord(
                TENANT_A, mismatchLoan, DisbursementStatus.DISBURSED, new BigDecimal("1000.00"), "AED", 1L));
        store.seedJournalEntry(new LedgerJournalEntry(
                UUID.randomUUID(), TENANT_A, mismatchLoan, LedgerEntrySide.DEBIT, "T-1",
                new BigDecimal("500.00"), "AED", Instant.now(FIXED_CLOCK)));
        store.seedJournalEntry(new LedgerJournalEntry(
                UUID.randomUUID(), TENANT_A, mismatchLoan, LedgerEntrySide.CREDIT, "B-1",
                new BigDecimal("500.00"), "AED", Instant.now(FIXED_CLOCK)));
        LedgerReconciliationReport mismatchReport = service.reconcileDisbursementLedger(TENANT_A, mismatchLoan);
        assertThat(mismatchReport.balanced()).isTrue();
        assertThat(mismatchReport.reconciled()).isFalse();

        // Direct store guards: missing loan in tenant scope + concurrent duplicate idempotency key
        DisbursementOutboxEvent dummyOutbox = new DisbursementOutboxEvent(
                UUID.randomUUID(), TENANT_A, loanId, DisbursementOutboxEvent.EVENT_TYPE, "{}", Instant.now(FIXED_CLOCK));
        DisbursementReceipt dummyReceipt = new DisbursementReceipt(
                UUID.randomUUID(), TENANT_A, loanId, "idem-dup-store",
                new BigDecimal("1000.00"), "AED", 1L, false, List.of(), dummyOutbox);
        IdempotencyRecord idemRecord = new IdempotencyRecord("idem-dup-store", "f".repeat(64), dummyReceipt);

        DisbursementLoanRecord missingUpdated = new DisbursementLoanRecord(
                TENANT_A, missingLoanId, DisbursementStatus.DISBURSED, new BigDecimal("1000.00"), "AED", 1L);
        assertThatThrownBy(() -> store.commitDisbursementAtomically(
                missingUpdated, 0L, idemRecord, List.of(), dummyOutbox))
                .isInstanceOf(SecurityException.class);

        DisbursementLoanRecord updatedLoan = new DisbursementLoanRecord(
                TENANT_A, loanId, DisbursementStatus.DISBURSED, new BigDecimal("1000.00"), "AED", 1L);
        store.commitDisbursementAtomically(updatedLoan, 0L, idemRecord, List.of(), dummyOutbox);

        DisbursementLoanRecord secondLoan = new DisbursementLoanRecord(
                TENANT_A, UUID.randomUUID(), DisbursementStatus.APPROVED, new BigDecimal("1000.00"), "AED", 0L);
        store.seedLoan(secondLoan);
        DisbursementLoanRecord secondUpdated = new DisbursementLoanRecord(
                TENANT_A, secondLoan.loanId(), DisbursementStatus.DISBURSED, new BigDecimal("1000.00"), "AED", 1L);
        assertThatThrownBy(() -> store.commitDisbursementAtomically(
                secondUpdated, 0L, idemRecord, List.of(), dummyOutbox))
                .isInstanceOf(IdempotencyConflictException.class);
    }

    private static int countRows(Connection conn, String tableName) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + tableName)) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
    }

    private static Path resolveMigrationPath() throws IOException {
        for (Path candidate : List.of(
                Path.of("lending-runtime/src/main/resources/db/migration/V1__lend_disbursement_idempotency_reconciliation_rls.sql"),
                Path.of("src/main/resources/db/migration/V1__lend_disbursement_idempotency_reconciliation_rls.sql"))) {
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IOException("Unable to locate V1__lend_disbursement_idempotency_reconciliation_rls.sql");
    }
}
