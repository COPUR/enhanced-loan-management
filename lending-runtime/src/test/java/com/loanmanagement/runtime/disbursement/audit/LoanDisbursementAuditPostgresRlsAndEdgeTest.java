package com.loanmanagement.runtime.disbursement.audit;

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
 * Real PostgreSQL 17 FORCE RLS + append-only trigger verification for
 * V182__lend_disbursement_audit_trail_rls.sql plus edge-guard branch coverage.
 */
class LoanDisbursementAuditPostgresRlsAndEdgeTest {

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T14:00:00Z"), ZoneOffset.UTC);

    @Test
    void postgres17EnforcesForceRlsAppendOnlyTriggerAndUniqueIdempotencyAcrossAllFourAuditTables() throws Exception {
        String migrationSql = Files.readString(resolveMigrationPath());
        UUID loanId = UUID.randomUUID();
        UUID idemId = UUID.randomUUID();
        UUID auditId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();

        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))) {
            postgres.start();

            try (Connection conn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                try (Statement st = conn.createStatement()) {
                    st.execute(migrationSql);
                    st.execute("CREATE ROLE elms182_rls_app NOLOGIN NOSUPERUSER NOBYPASSRLS");
                    st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON "
                            + "loan_disbursement_audit_ledger, "
                            + "loan_disbursement_audit_idempotency, "
                            + "loan_disbursement_audit_trail, "
                            + "loan_disbursement_audit_outbox "
                            + "TO elms182_rls_app");
                }

                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms182_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_A + "', true)");
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_disbursement_audit_ledger "
                                + "(tenant_id, id, approved_principal, currency, disbursed, version, last_audit_sequence, last_audit_hash) "
                                + "VALUES (?::uuid, ?::uuid, 30000.00, 'AED', TRUE, 1, 1, ?)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, loanId.toString());
                    ps.setString(3, "a".repeat(64));
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_disbursement_audit_idempotency "
                                + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, receipt_json) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-pg-182-001', ?, '{\"ok\":true}'::jsonb)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, idemId.toString());
                    ps.setString(3, loanId.toString());
                    ps.setString(4, "b".repeat(64));
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                // Duplicate (tenant_id, idempotency_key) rejected by UNIQUE constraint
                var spDup = conn.setSavepoint("dup_idem");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_disbursement_audit_idempotency "
                                    + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, receipt_json) "
                                    + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-pg-182-001', ?, '{\"ok\":true}'::jsonb)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.setString(3, loanId.toString());
                        ps.setString(4, "c".repeat(64));
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spDup);

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_disbursement_audit_trail "
                                + "(tenant_id, id, loan_id, sequence_number, transition_type, outcome, idempotency_key, "
                                + "payload_fingerprint, principal_amount, currency, actor_role, correlation_id, previous_hash, entry_hash) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 1, 'DISBURSEMENT_EXECUTED', 'ACCEPTED', 'idem-pg-182-001', "
                                + "?, 30000.00, 'AED', 'owner', 'corr-pg-182', 'GENESIS', ?)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, auditId.toString());
                    ps.setString(3, loanId.toString());
                    ps.setString(4, "b".repeat(64));
                    ps.setString(5, "a".repeat(64));
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                // Append-only trigger rejects UPDATE and DELETE on audit trail
                var spUpdate = conn.setSavepoint("audit_update_forbidden");
                assertThatThrownBy(() -> {
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate("UPDATE loan_disbursement_audit_trail SET actor_role = 'tampered'");
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spUpdate);

                var spDelete = conn.setSavepoint("audit_delete_forbidden");
                assertThatThrownBy(() -> {
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate("DELETE FROM loan_disbursement_audit_trail");
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spDelete);

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_disbursement_audit_outbox "
                                + "(tenant_id, id, loan_id, event_type, payload) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 'evt.ln.loan.disbursement-audit-recorded.v1', '{\"recorded\":true}'::jsonb)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, outboxId.toString());
                    ps.setString(3, loanId.toString());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                assertThat(countRows(conn, "loan_disbursement_audit_ledger")).isEqualTo(1);
                assertThat(countRows(conn, "loan_disbursement_audit_idempotency")).isEqualTo(1);
                assertThat(countRows(conn, "loan_disbursement_audit_trail")).isEqualTo(1);
                assertThat(countRows(conn, "loan_disbursement_audit_outbox")).isEqualTo(1);
                conn.commit();

                // Tenant B sees 0 rows across all 4 tables and is rejected by WITH CHECK on cross-tenant write
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms182_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_B + "', true)");
                }
                assertThat(countRows(conn, "loan_disbursement_audit_ledger")).isZero();
                assertThat(countRows(conn, "loan_disbursement_audit_idempotency")).isZero();
                assertThat(countRows(conn, "loan_disbursement_audit_trail")).isZero();
                assertThat(countRows(conn, "loan_disbursement_audit_outbox")).isZero();

                var spCross = conn.setSavepoint("cross_tenant_write");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_disbursement_audit_ledger (tenant_id, id, approved_principal, currency) "
                                    + "VALUES (?::uuid, ?::uuid, 1000.00, 'AED')")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spCross);
                conn.commit();

                // Unset app.current_tenant fails closed with 0 visible rows across all 4 tables
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms182_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '', true)");
                }
                assertThat(countRows(conn, "loan_disbursement_audit_ledger")).isZero();
                assertThat(countRows(conn, "loan_disbursement_audit_idempotency")).isZero();
                assertThat(countRows(conn, "loan_disbursement_audit_trail")).isZero();
                assertThat(countRows(conn, "loan_disbursement_audit_outbox")).isZero();
                conn.commit();
            }
        }
    }

    @Test
    void coversRequestValidationChainAnomaliesAlreadyDisbursedAndDirectStoreGuards() {
        UUID loanId = UUID.randomUUID();
        assertThatThrownBy(() -> new DisbursementAuditRequest(
                TENANT_A, loanId, null, new BigDecimal("100.00"), "AED", "owner", "corr", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-neg", new BigDecimal("-1.00"), "AED", "owner", "corr", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-ccy-null", new BigDecimal("100.00"), null, "owner", "corr", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-ccy-blank", new BigDecimal("100.00"), "   ", "owner", "corr", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-actor-null", new BigDecimal("100.00"), "AED", null, "corr", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-actor-blank", new BigDecimal("100.00"), "AED", " ", "corr", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-corr-null", new BigDecimal("100.00"), "AED", "owner", null, 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-corr-blank", new BigDecimal("100.00"), "AED", "owner", " ", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-neg-ver", new BigDecimal("100.00"), "AED", "owner", "corr", -1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementAuditEntry(
                UUID.randomUUID(), TENANT_A, loanId, 0L, AuditTransitionType.DISBURSEMENT_EXECUTED,
                AuditOutcomeStatus.ACCEPTED, "k", "f".repeat(64), BigDecimal.TEN, "AED",
                "owner", "corr", "GENESIS", "h".repeat(64), Instant.now(FIXED_CLOCK)))
                .isInstanceOf(IllegalArgumentException.class);

        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        DisbursementAuditTrailService service = new DisbursementAuditTrailService(store, FIXED_CLOCK);
        UUID missingLoanId = UUID.randomUUID();

        // Missing loan in service
        assertThatThrownBy(() -> service.recordAndExecuteDisbursement(new DisbursementAuditRequest(
                TENANT_A, missingLoanId, "idem-missing", new BigDecimal("100.00"), "AED", "owner", "corr", 0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Loan not found");
        assertThatThrownBy(() -> service.verifyAuditTrailAndReconcile(TENANT_A, missingLoanId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Loan not found");

        // Already disbursed loan with a NEW idempotency key -> IllegalStateException
        store.seedLoan(new DisbursementAuditLedgerState(
                TENANT_A, loanId, new BigDecimal("1000.00"), "AED", true, 1L, 0L, DisbursementAuditEntry.GENESIS_HASH));
        assertThatThrownBy(() -> service.recordAndExecuteDisbursement(new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-new-after-disbursed", new BigDecimal("1000.00"), "AED", "owner", "corr", 1L)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already disbursed");

        // Empty audit trail on disbursed loan -> chainIntact=true, reconciled=false
        AuditChainVerificationReport emptyReport = service.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(emptyReport.chainIntact()).isTrue();
        assertThat(emptyReport.reconciled()).isFalse();

        // Sequence gap anomaly
        UUID gapLoanId = UUID.randomUUID();
        store.seedLoan(new DisbursementAuditLedgerState(
                TENANT_A, gapLoanId, new BigDecimal("1000.00"), "AED", true, 1L, 2L, "h".repeat(64)));
        store.seedAuditEntry(new DisbursementAuditEntry(
                UUID.randomUUID(), TENANT_A, gapLoanId, 2L, AuditTransitionType.DISBURSEMENT_EXECUTED,
                AuditOutcomeStatus.ACCEPTED, "idem-gap", "f".repeat(64), new BigDecimal("1000.00"), "AED",
                "owner", "corr", DisbursementAuditEntry.GENESIS_HASH, "h".repeat(64), Instant.now(FIXED_CLOCK)));
        AuditChainVerificationReport gapReport = service.verifyAuditTrailAndReconcile(TENANT_A, gapLoanId);
        assertThat(gapReport.chainIntact()).isFalse();
        assertThat(gapReport.brokenReason()).contains("sequence gap");

        // PreviousHash mismatch anomaly
        UUID prevLoanId = UUID.randomUUID();
        store.seedLoan(new DisbursementAuditLedgerState(
                TENANT_A, prevLoanId, new BigDecimal("1000.00"), "AED", true, 1L, 1L, "h".repeat(64)));
        store.seedAuditEntry(new DisbursementAuditEntry(
                UUID.randomUUID(), TENANT_A, prevLoanId, 1L, AuditTransitionType.DISBURSEMENT_EXECUTED,
                AuditOutcomeStatus.ACCEPTED, "idem-prev", "f".repeat(64), new BigDecimal("1000.00"), "AED",
                "owner", "corr", "WRONG_PREV", "h".repeat(64), Instant.now(FIXED_CLOCK)));
        AuditChainVerificationReport prevReport = service.verifyAuditTrailAndReconcile(TENANT_A, prevLoanId);
        assertThat(prevReport.chainIntact()).isFalse();
        assertThat(prevReport.brokenReason()).contains("previousHash mismatch");

        // Direct store guards: missing loan & concurrent duplicate idempotency key
        Instant now = Instant.now(FIXED_CLOCK);
        DisbursementAuditEntry dummyEntry = new DisbursementAuditEntry(
                UUID.randomUUID(), TENANT_A, loanId, 1L, AuditTransitionType.DISBURSEMENT_EXECUTED,
                AuditOutcomeStatus.ACCEPTED, "idem-store-dup", "f".repeat(64), new BigDecimal("1000.00"), "AED",
                "owner", "corr", DisbursementAuditEntry.GENESIS_HASH, "a".repeat(64), now);
        DisbursementAuditOutboxEvent dummyOutbox = new DisbursementAuditOutboxEvent(
                UUID.randomUUID(), TENANT_A, loanId, DisbursementAuditOutboxEvent.EVENT_TYPE, "{}", now);
        DisbursementAuditReceipt dummyReceipt = new DisbursementAuditReceipt(
                UUID.randomUUID(), TENANT_A, loanId, "idem-store-dup",
                new BigDecimal("1000.00"), "AED", 2L, false, dummyEntry, dummyOutbox);
        StoredAuditIdempotency idemRecord = new StoredAuditIdempotency("idem-store-dup", "f".repeat(64), dummyReceipt);

        DisbursementAuditLedgerState missingState = new DisbursementAuditLedgerState(
                TENANT_A, missingLoanId, new BigDecimal("1000.00"), "AED", true, 1L, 1L, "a".repeat(64));
        assertThatThrownBy(() -> store.commitAuditedTransitionAtomically(
                missingState, 0L, idemRecord, dummyEntry, dummyOutbox))
                .isInstanceOf(SecurityException.class);

        DisbursementAuditLedgerState nextState = new DisbursementAuditLedgerState(
                TENANT_A, loanId, new BigDecimal("1000.00"), "AED", true, 2L, 1L, "a".repeat(64));
        store.commitAuditedTransitionAtomically(nextState, 1L, idemRecord, dummyEntry, dummyOutbox);

        UUID secondLoanId = UUID.randomUUID();
        store.seedLoan(new DisbursementAuditLedgerState(
                TENANT_A, secondLoanId, new BigDecimal("1000.00"), "AED", false, 0L, 0L, DisbursementAuditEntry.GENESIS_HASH));
        DisbursementAuditLedgerState secondNext = new DisbursementAuditLedgerState(
                TENANT_A, secondLoanId, new BigDecimal("1000.00"), "AED", true, 1L, 1L, "a".repeat(64));
        assertThatThrownBy(() -> store.commitAuditedTransitionAtomically(
                secondNext, 0L, idemRecord, dummyEntry, dummyOutbox))
                .isInstanceOf(DisbursementAuditConflictException.class);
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
                Path.of("lending-runtime/src/main/resources/db/migration/V182__lend_disbursement_audit_trail_rls.sql"),
                Path.of("src/main/resources/db/migration/V182__lend_disbursement_audit_trail_rls.sql"))) {
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IOException("Unable to locate V182__lend_disbursement_audit_trail_rls.sql");
    }
}
