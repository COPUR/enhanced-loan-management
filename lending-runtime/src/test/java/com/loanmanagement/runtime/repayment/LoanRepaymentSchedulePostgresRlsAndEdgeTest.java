package com.loanmanagement.runtime.repayment;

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
 * Real PostgreSQL 17 FORCE RLS verification for V1__lend_repayment_schedule_reconciliation_rls.sql
 * plus edge-guard branch coverage across com.loanmanagement.runtime.repayment.
 */
class LoanRepaymentSchedulePostgresRlsAndEdgeTest {

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-29T23:00:00Z"), ZoneOffset.UTC);

    @Test
    void postgres17EnforcesForceRlsNonNegativeCheckAndUniqueIdempotencyAcrossAllFourRepaymentTables() throws Exception {
        String migrationSql = Files.readString(resolveMigrationPath());
        UUID loanId = UUID.randomUUID();
        UUID instId = UUID.randomUUID();
        UUID idemId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();

        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))) {
            postgres.start();

            try (Connection conn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                try (Statement st = conn.createStatement()) {
                    st.execute(migrationSql);
                    st.execute("CREATE ROLE elms145_rls_app NOLOGIN NOSUPERUSER NOBYPASSRLS");
                    st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON "
                            + "loan_repayment_ledger, "
                            + "loan_repayment_installments, "
                            + "loan_repayment_idempotency, "
                            + "loan_repayment_outbox "
                            + "TO elms145_rls_app");
                }

                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms145_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_A + "', true)");
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_ledger "
                                + "(tenant_id, id, original_principal, remaining_principal, accrued_interest, currency, status, version) "
                                + "VALUES (?::uuid, ?::uuid, 10000.00, 5000.00, 0.00, 'AED', 'ACTIVE', 1)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, loanId.toString());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                // CHECK (remaining_principal >= 0) rejects negative principal drift at DB layer
                var spNeg = conn.setSavepoint("neg_principal");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_repayment_ledger "
                                    + "(tenant_id, id, original_principal, remaining_principal, accrued_interest, currency, status, version) "
                                    + "VALUES (?::uuid, ?::uuid, 1000.00, -1.00, 0.00, 'AED', 'ACTIVE', 0)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spNeg);

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_installments "
                                + "(tenant_id, id, loan_id, installment_number, scheduled_principal, scheduled_interest, paid_principal, paid_interest, settled) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 1, 5000.00, 350.00, 5000.00, 350.00, TRUE)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, instId.toString());
                    ps.setString(3, loanId.toString());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_idempotency "
                                + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, receipt_json) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-pg-145-001', ?, '{\"ok\":true}'::jsonb)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, idemId.toString());
                    ps.setString(3, loanId.toString());
                    ps.setString(4, "a".repeat(64));
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                var spDup = conn.setSavepoint("dup_idem");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_repayment_idempotency "
                                    + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, receipt_json) "
                                    + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-pg-145-001', ?, '{\"ok\":true}'::jsonb)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.setString(3, loanId.toString());
                        ps.setString(4, "b".repeat(64));
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spDup);

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_outbox "
                                + "(tenant_id, id, loan_id, event_type, payload) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 'evt.ln.loan.repayment-reconciled.v1', '{\"reconciled\":true}'::jsonb)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, outboxId.toString());
                    ps.setString(3, loanId.toString());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                assertThat(countRows(conn, "loan_repayment_ledger")).isEqualTo(1);
                assertThat(countRows(conn, "loan_repayment_installments")).isEqualTo(1);
                assertThat(countRows(conn, "loan_repayment_idempotency")).isEqualTo(1);
                assertThat(countRows(conn, "loan_repayment_outbox")).isEqualTo(1);
                conn.commit();

                // Tenant B sees 0 rows across all 4 tables and is rejected by WITH CHECK on cross-tenant write
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms145_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_B + "', true)");
                }
                assertThat(countRows(conn, "loan_repayment_ledger")).isZero();
                assertThat(countRows(conn, "loan_repayment_installments")).isZero();
                assertThat(countRows(conn, "loan_repayment_idempotency")).isZero();
                assertThat(countRows(conn, "loan_repayment_outbox")).isZero();

                var spCross = conn.setSavepoint("cross_tenant_write");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_repayment_ledger "
                                    + "(tenant_id, id, original_principal, remaining_principal, accrued_interest, currency, status, version) "
                                    + "VALUES (?::uuid, ?::uuid, 1000.00, 1000.00, 0.00, 'AED', 'ACTIVE', 0)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spCross);
                conn.commit();

                // Unset app.current_tenant fails closed with 0 visible rows across all 4 tables
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms145_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '', true)");
                }
                assertThat(countRows(conn, "loan_repayment_ledger")).isZero();
                assertThat(countRows(conn, "loan_repayment_installments")).isZero();
                assertThat(countRows(conn, "loan_repayment_idempotency")).isZero();
                assertThat(countRows(conn, "loan_repayment_outbox")).isZero();
                conn.commit();
            }
        }
    }

    @Test
    void coversMissingLoanPaidOffLoanRequestValidationAndDirectStoreGuards() {
        UUID loanId = UUID.randomUUID();
        assertThatThrownBy(() -> new RepaymentAllocationRequest(
                TENANT_A, loanId, null, new BigDecimal("100.00"), "AED", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAllocationRequest(
                TENANT_A, loanId, "idem-null-ccy", new BigDecimal("100.00"), null, 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAllocationRequest(
                TENANT_A, loanId, "idem-blank-ccy", new BigDecimal("100.00"), "   ", 0L))
                .isInstanceOf(IllegalArgumentException.class);

        InMemoryLoanRepaymentScheduleStore store = new InMemoryLoanRepaymentScheduleStore();
        LoanRepaymentReconciliationService service = new LoanRepaymentReconciliationService(store, FIXED_CLOCK);
        UUID missingLoanId = UUID.randomUUID();

        assertThatThrownBy(() -> service.allocateRepayment(new RepaymentAllocationRequest(
                TENANT_A, missingLoanId, "idem-missing", new BigDecimal("100.00"), "AED", 0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Loan not found");
        assertThatThrownBy(() -> service.reconcileSchedule(TENANT_A, missingLoanId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Loan not found");

        // PAID_OFF loan cannot accept new repayment
        store.seedLoan(new LoanRepaymentLedgerRecord(
                TENANT_A,
                loanId,
                new BigDecimal("1000.00"),
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                "AED",
                RepaymentScheduleStatus.PAID_OFF,
                List.of(new ScheduleInstallmentRecord(1, new BigDecimal("1000.00"), BigDecimal.ZERO, new BigDecimal("1000.00"), BigDecimal.ZERO, true)),
                1L
        ));
        assertThatThrownBy(() -> service.allocateRepayment(new RepaymentAllocationRequest(
                TENANT_A, loanId, "idem-paidoff", new BigDecimal("10.00"), "AED", 1L)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ACTIVE");

        // Direct store guards: missing loan & concurrent duplicate idempotency key
        RepaymentOutboxEvent outbox = new RepaymentOutboxEvent(
                UUID.randomUUID(), TENANT_A, loanId, RepaymentOutboxEvent.EVENT_TYPE, "{}", Instant.now(FIXED_CLOCK));
        RepaymentAllocationReceipt receipt = new RepaymentAllocationReceipt(
                UUID.randomUUID(), TENANT_A, loanId, "idem-store-dup",
                new BigDecimal("100.00"), BigDecimal.ZERO, new BigDecimal("100.00"),
                BigDecimal.ZERO, BigDecimal.ZERO, "AED", RepaymentScheduleStatus.PAID_OFF, 2L, false, outbox);
        RepaymentIdempotencyRecord idemRecord = new RepaymentIdempotencyRecord("idem-store-dup", "c".repeat(64), receipt);

        LoanRepaymentLedgerRecord missingUpdated = new LoanRepaymentLedgerRecord(
                TENANT_A, missingLoanId, new BigDecimal("1000.00"), BigDecimal.ZERO, BigDecimal.ZERO,
                "AED", RepaymentScheduleStatus.PAID_OFF, List.of(), 1L);
        assertThatThrownBy(() -> store.commitRepaymentAtomically(missingUpdated, 0L, idemRecord, outbox))
                .isInstanceOf(SecurityException.class);

        LoanRepaymentLedgerRecord updated = new LoanRepaymentLedgerRecord(
                TENANT_A, loanId, new BigDecimal("1000.00"), BigDecimal.ZERO, BigDecimal.ZERO,
                "AED", RepaymentScheduleStatus.PAID_OFF, List.of(), 2L);
        store.commitRepaymentAtomically(updated, 1L, idemRecord, outbox);

        UUID secondLoanId = UUID.randomUUID();
        store.seedLoan(new LoanRepaymentLedgerRecord(
                TENANT_A, secondLoanId, new BigDecimal("1000.00"), new BigDecimal("1000.00"), BigDecimal.ZERO,
                "AED", RepaymentScheduleStatus.ACTIVE, List.of(), 0L));
        LoanRepaymentLedgerRecord secondUpdated = new LoanRepaymentLedgerRecord(
                TENANT_A, secondLoanId, new BigDecimal("1000.00"), BigDecimal.ZERO, BigDecimal.ZERO,
                "AED", RepaymentScheduleStatus.PAID_OFF, List.of(), 1L);
        assertThatThrownBy(() -> store.commitRepaymentAtomically(secondUpdated, 0L, idemRecord, outbox))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Concurrent duplicate");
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
                Path.of("lending-runtime/src/main/resources/db/migration/V1__lend_repayment_schedule_reconciliation_rls.sql"),
                Path.of("src/main/resources/db/migration/V1__lend_repayment_schedule_reconciliation_rls.sql"))) {
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IOException("Unable to locate V1__lend_repayment_schedule_reconciliation_rls.sql");
    }
}
