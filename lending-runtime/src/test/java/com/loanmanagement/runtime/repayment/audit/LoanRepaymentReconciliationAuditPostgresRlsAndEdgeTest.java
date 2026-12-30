package com.loanmanagement.runtime.repayment.audit;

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
 * Real PostgreSQL 17 FORCE RLS, principal conservation CHECK, and append-only trigger verification
 * for V185__lend_repayment_reconciliation_audit_trail_rls.sql plus edge-guard branch coverage.
 */
class LoanRepaymentReconciliationAuditPostgresRlsAndEdgeTest {

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T19:00:00Z"), ZoneOffset.UTC);

    @Test
    void postgres17EnforcesForceRlsBalanceConservationAppendOnlyTriggerAndUniqueIdempotencyAcrossAllFiveTables()
            throws Exception {
        String migrationSql = Files.readString(resolveMigrationPath());
        UUID loanId = UUID.randomUUID();
        UUID instId = UUID.randomUUID();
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
                    st.execute("CREATE ROLE elms185_rls_app NOLOGIN NOSUPERUSER NOBYPASSRLS");
                    st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON "
                            + "loan_repayment_audit_ledger, "
                            + "loan_repayment_audit_installments, "
                            + "loan_repayment_audit_idempotency, "
                            + "loan_repayment_audit_trail, "
                            + "loan_repayment_audit_outbox "
                            + "TO elms185_rls_app");
                }

                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms185_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_A + "', true)");
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_audit_ledger "
                                + "(tenant_id, id, currency, original_principal, remaining_principal, "
                                + "total_interest_accrued, total_principal_paid, total_interest_paid, status, version, "
                                + "last_audit_sequence, last_audit_hash) "
                                + "VALUES (?::uuid, ?::uuid, 'AED', 12000.00, 8000.00, 600.00, 4000.00, 300.00, "
                                + "'ACTIVE', 1, 1, ?)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, loanId.toString());
                    ps.setString(3, "a".repeat(64));
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                // Violating remaining_principal + total_principal_paid = original_principal is rejected by CHECK
                var spDrift = conn.setSavepoint("ledger_drift");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_repayment_audit_ledger "
                                    + "(tenant_id, id, currency, original_principal, remaining_principal, "
                                    + "total_interest_accrued, total_principal_paid, total_interest_paid) "
                                    + "VALUES (?::uuid, ?::uuid, 'AED', 5000.00, 4000.00, 200.00, 500.00, 0.00)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spDrift);

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_audit_installments "
                                + "(tenant_id, id, loan_id, installment_number, scheduled_principal, scheduled_interest, "
                                + "paid_principal, paid_interest) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 1, 4000.00, 300.00, 4000.00, 300.00)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, instId.toString());
                    ps.setString(3, loanId.toString());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_audit_idempotency "
                                + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, receipt_json) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-pg-185-001', ?, '{\"ok\":true}'::jsonb)")) {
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
                            "INSERT INTO loan_repayment_audit_idempotency "
                                    + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, receipt_json) "
                                    + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-pg-185-001', ?, '{\"ok\":true}'::jsonb)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.setString(3, loanId.toString());
                        ps.setString(4, "c".repeat(64));
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spDup);

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_audit_trail "
                                + "(tenant_id, id, loan_id, sequence_number, transition_type, outcome, idempotency_key, "
                                + "payload_fingerprint, payment_amount, principal_applied, interest_applied, "
                                + "remaining_principal_after, remaining_interest_after, currency, actor_role, "
                                + "correlation_id, previous_hash, entry_hash) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 1, 'REPAYMENT_APPLIED', 'ACCEPTED', 'idem-pg-185-001', "
                                + "?, 4300.00, 4000.00, 300.00, 8000.00, 300.00, 'AED', 'owner', 'corr-pg-185', 'GENESIS', ?)")) {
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
                        st.executeUpdate("UPDATE loan_repayment_audit_trail SET actor_role = 'tampered'");
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spUpdate);

                var spDelete = conn.setSavepoint("audit_delete_forbidden");
                assertThatThrownBy(() -> {
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate("DELETE FROM loan_repayment_audit_trail");
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spDelete);

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_audit_outbox "
                                + "(tenant_id, id, loan_id, event_type, payload) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 'evt.ln.loan.repayment-reconciliation-audit-recorded.v1', '{\"recorded\":true}'::jsonb)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, outboxId.toString());
                    ps.setString(3, loanId.toString());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                assertThat(countRows(conn, "loan_repayment_audit_ledger")).isEqualTo(1);
                assertThat(countRows(conn, "loan_repayment_audit_installments")).isEqualTo(1);
                assertThat(countRows(conn, "loan_repayment_audit_idempotency")).isEqualTo(1);
                assertThat(countRows(conn, "loan_repayment_audit_trail")).isEqualTo(1);
                assertThat(countRows(conn, "loan_repayment_audit_outbox")).isEqualTo(1);
                conn.commit();

                // Tenant B sees 0 rows across all 5 tables and is rejected by WITH CHECK on cross-tenant write
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms185_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_B + "', true)");
                }
                assertThat(countRows(conn, "loan_repayment_audit_ledger")).isZero();
                assertThat(countRows(conn, "loan_repayment_audit_installments")).isZero();
                assertThat(countRows(conn, "loan_repayment_audit_idempotency")).isZero();
                assertThat(countRows(conn, "loan_repayment_audit_trail")).isZero();
                assertThat(countRows(conn, "loan_repayment_audit_outbox")).isZero();

                var spCross = conn.setSavepoint("cross_tenant_write");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_repayment_audit_ledger "
                                    + "(tenant_id, id, currency, original_principal, remaining_principal, total_interest_accrued) "
                                    + "VALUES (?::uuid, ?::uuid, 'AED', 1000.00, 1000.00, 50.00)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spCross);
                conn.commit();

                // Unset app.current_tenant fails closed with 0 visible rows across all 5 tables
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms185_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '', true)");
                }
                assertThat(countRows(conn, "loan_repayment_audit_ledger")).isZero();
                assertThat(countRows(conn, "loan_repayment_audit_installments")).isZero();
                assertThat(countRows(conn, "loan_repayment_audit_idempotency")).isZero();
                assertThat(countRows(conn, "loan_repayment_audit_trail")).isZero();
                assertThat(countRows(conn, "loan_repayment_audit_outbox")).isZero();
                conn.commit();
            }
        }
    }

    @Test
    void coversRequestValidationInstallmentGuardsPaidOffRejectionChainAnomaliesDriftBranchesAndStoreGuards() {
        UUID loanId = UUID.randomUUID();
        assertThatThrownBy(() -> new RepaymentAuditRequest(
                TENANT_A, loanId, null, new BigDecimal("100.00"), "AED", "owner", "corr", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-ccy-null", new BigDecimal("100.00"), null, "owner", "corr", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-ccy-short", new BigDecimal("100.00"), "AE", "owner", "corr", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-actor-null", new BigDecimal("100.00"), "AED", null, "corr", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-actor-blank", new BigDecimal("100.00"), "AED", " ", "corr", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-corr-null", new BigDecimal("100.00"), "AED", "owner", null, 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-corr-blank", new BigDecimal("100.00"), "AED", "owner", " ", 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-neg-ver", new BigDecimal("100.00"), "AED", "owner", "corr", -1L))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new RepaymentScheduleInstallment(
                0, BigDecimal.TEN, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentScheduleInstallment(
                1, new BigDecimal("-1.00"), BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentScheduleInstallment(
                1, BigDecimal.TEN, BigDecimal.ONE, new BigDecimal("-1.00"), BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class);

        RepaymentScheduleInstallment validInst = new RepaymentScheduleInstallment(
                1, new BigDecimal("1000.00"), new BigDecimal("50.00"), BigDecimal.ZERO, BigDecimal.ZERO);
        assertThat(validInst.remainingTotal()).isEqualByComparingTo("1050.00");

        assertThatThrownBy(() -> new RepaymentAuditEntry(
                UUID.randomUUID(), TENANT_A, loanId, 0L, RepaymentAuditTransitionType.REPAYMENT_APPLIED,
                RepaymentAuditOutcomeStatus.ACCEPTED, "k", "f".repeat(64), BigDecimal.TEN, BigDecimal.TEN,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "AED", "owner", "corr", "GENESIS",
                "h".repeat(64), Instant.now(FIXED_CLOCK)))
                .isInstanceOf(IllegalArgumentException.class);

        InMemoryRepaymentAuditStore store = new InMemoryRepaymentAuditStore();
        RepaymentReconciliationAuditTrailService service =
                new RepaymentReconciliationAuditTrailService(store, FIXED_CLOCK);
        UUID missingLoanId = UUID.randomUUID();

        // Missing loan in service
        assertThatThrownBy(() -> service.recordAndApplyRepayment(new RepaymentAuditRequest(
                TENANT_A, missingLoanId, "idem-missing", new BigDecimal("100.00"), "AED", "owner", "corr", 0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Loan not found");
        assertThatThrownBy(() -> service.verifyAuditTrailAndReconcile(TENANT_A, missingLoanId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Loan not found");

        // Paid-off loan rejects further repayment
        RepaymentScheduleInstallment paidInst = new RepaymentScheduleInstallment(
                1, new BigDecimal("1000.00"), new BigDecimal("50.00"),
                new BigDecimal("1000.00"), new BigDecimal("50.00"));
        store.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, loanId, "AED", new BigDecimal("1000.00"), BigDecimal.ZERO,
                new BigDecimal("50.00"), new BigDecimal("1000.00"), new BigDecimal("50.00"),
                RepaymentLedgerStatus.PAID_OFF, 1L, 0L, RepaymentAuditEntry.GENESIS_HASH, List.of(paidInst)));
        assertThatThrownBy(() -> service.recordAndApplyRepayment(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-paid-off", new BigDecimal("10.00"), "AED", "owner", "corr", 1L)))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .satisfies(ex -> assertThat(((RepaymentBalanceDriftException) ex).errorCode())
                        .isEqualTo("LOAN_ALREADY_PAID_OFF"));

        // Empty audit trail on balanced loan -> chainIntact=true, scheduleBalanced=true, reconciled=false
        RepaymentAuditVerificationReport emptyReport = service.verifyAuditTrailAndReconcile(TENANT_A, loanId);
        assertThat(emptyReport.chainIntact()).isTrue();
        assertThat(emptyReport.scheduleBalanced()).isTrue();
        assertThat(emptyReport.reconciled()).isFalse();

        // Schedule drift invariants: empty schedule, negative ledger, installment overpaid, mismatched sums
        UUID emptySchedId = UUID.randomUUID();
        store.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, emptySchedId, "AED", new BigDecimal("1000.00"), new BigDecimal("1000.00"),
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                RepaymentLedgerStatus.ACTIVE, 0L, 0L, RepaymentAuditEntry.GENESIS_HASH, List.of()));
        assertThat(service.verifyAuditTrailAndReconcile(TENANT_A, emptySchedId).scheduleBalanced()).isFalse();

        UUID negLedgerId = UUID.randomUUID();
        store.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, negLedgerId, "AED", new BigDecimal("1000.00"), new BigDecimal("-1.00"),
                BigDecimal.ZERO, new BigDecimal("1001.00"), BigDecimal.ZERO,
                RepaymentLedgerStatus.ACTIVE, 0L, 0L, RepaymentAuditEntry.GENESIS_HASH, List.of(validInst)));
        assertThat(service.verifyAuditTrailAndReconcile(TENANT_A, negLedgerId).scheduleBalanced()).isFalse();

        UUID zeroOrigId = UUID.randomUUID();
        store.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, zeroOrigId, "AED", BigDecimal.ZERO, BigDecimal.ZERO,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                RepaymentLedgerStatus.ACTIVE, 0L, 0L, RepaymentAuditEntry.GENESIS_HASH, List.of(validInst)));
        assertThat(service.verifyAuditTrailAndReconcile(TENANT_A, zeroOrigId).scheduleBalanced()).isFalse();

        UUID overpaidInstId = UUID.randomUUID();
        RepaymentScheduleInstallment overpaidInst = new RepaymentScheduleInstallment(
                1, new BigDecimal("1000.00"), new BigDecimal("50.00"),
                new BigDecimal("1100.00"), BigDecimal.ZERO);
        store.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, overpaidInstId, "AED", new BigDecimal("1000.00"), new BigDecimal("1000.00"),
                new BigDecimal("50.00"), BigDecimal.ZERO, BigDecimal.ZERO,
                RepaymentLedgerStatus.ACTIVE, 0L, 0L, RepaymentAuditEntry.GENESIS_HASH, List.of(overpaidInst)));
        assertThat(service.verifyAuditTrailAndReconcile(TENANT_A, overpaidInstId).scheduleBalanced()).isFalse();

        UUID badSchedPrincipalId = UUID.randomUUID();
        store.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, badSchedPrincipalId, "AED", new BigDecimal("2000.00"), new BigDecimal("2000.00"),
                new BigDecimal("50.00"), BigDecimal.ZERO, BigDecimal.ZERO,
                RepaymentLedgerStatus.ACTIVE, 0L, 0L, RepaymentAuditEntry.GENESIS_HASH, List.of(validInst)));
        assertThat(service.verifyAuditTrailAndReconcile(TENANT_A, badSchedPrincipalId).scheduleBalanced()).isFalse();

        UUID badSchedInterestId = UUID.randomUUID();
        store.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, badSchedInterestId, "AED", new BigDecimal("1000.00"), new BigDecimal("1000.00"),
                new BigDecimal("99.00"), BigDecimal.ZERO, BigDecimal.ZERO,
                RepaymentLedgerStatus.ACTIVE, 0L, 0L, RepaymentAuditEntry.GENESIS_HASH, List.of(validInst)));
        assertThat(service.verifyAuditTrailAndReconcile(TENANT_A, badSchedInterestId).scheduleBalanced()).isFalse();

        UUID badPaidPrincipalId = UUID.randomUUID();
        store.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, badPaidPrincipalId, "AED", new BigDecimal("1000.00"), new BigDecimal("900.00"),
                new BigDecimal("50.00"), new BigDecimal("100.00"), BigDecimal.ZERO,
                RepaymentLedgerStatus.ACTIVE, 0L, 0L, RepaymentAuditEntry.GENESIS_HASH, List.of(validInst)));
        assertThat(service.verifyAuditTrailAndReconcile(TENANT_A, badPaidPrincipalId).scheduleBalanced()).isFalse();

        UUID badPaidInterestId = UUID.randomUUID();
        store.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, badPaidInterestId, "AED", new BigDecimal("1000.00"), new BigDecimal("1000.00"),
                new BigDecimal("50.00"), BigDecimal.ZERO, new BigDecimal("10.00"),
                RepaymentLedgerStatus.ACTIVE, 0L, 0L, RepaymentAuditEntry.GENESIS_HASH, List.of(validInst)));
        assertThat(service.verifyAuditTrailAndReconcile(TENANT_A, badPaidInterestId).scheduleBalanced()).isFalse();

        // Sequence gap anomaly
        UUID gapLoanId = UUID.randomUUID();
        store.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, gapLoanId, "AED", new BigDecimal("1000.00"), new BigDecimal("1000.00"),
                new BigDecimal("50.00"), BigDecimal.ZERO, BigDecimal.ZERO,
                RepaymentLedgerStatus.ACTIVE, 1L, 2L, "h".repeat(64), List.of(validInst)));
        store.seedAuditEntry(new RepaymentAuditEntry(
                UUID.randomUUID(), TENANT_A, gapLoanId, 2L, RepaymentAuditTransitionType.REPAYMENT_APPLIED,
                RepaymentAuditOutcomeStatus.ACCEPTED, "idem-gap", "f".repeat(64), new BigDecimal("100.00"),
                new BigDecimal("50.00"), new BigDecimal("50.00"), new BigDecimal("950.00"), BigDecimal.ZERO,
                "AED", "owner", "corr", RepaymentAuditEntry.GENESIS_HASH, "h".repeat(64), Instant.now(FIXED_CLOCK)));
        RepaymentAuditVerificationReport gapReport = service.verifyAuditTrailAndReconcile(TENANT_A, gapLoanId);
        assertThat(gapReport.chainIntact()).isFalse();
        assertThat(gapReport.brokenReason()).contains("sequence gap");

        // PreviousHash mismatch anomaly
        UUID prevLoanId = UUID.randomUUID();
        store.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, prevLoanId, "AED", new BigDecimal("1000.00"), new BigDecimal("1000.00"),
                new BigDecimal("50.00"), BigDecimal.ZERO, BigDecimal.ZERO,
                RepaymentLedgerStatus.ACTIVE, 1L, 1L, "h".repeat(64), List.of(validInst)));
        store.seedAuditEntry(new RepaymentAuditEntry(
                UUID.randomUUID(), TENANT_A, prevLoanId, 1L, RepaymentAuditTransitionType.REPAYMENT_APPLIED,
                RepaymentAuditOutcomeStatus.ACCEPTED, "idem-prev", "f".repeat(64), new BigDecimal("100.00"),
                new BigDecimal("50.00"), new BigDecimal("50.00"), new BigDecimal("950.00"), BigDecimal.ZERO,
                "AED", "owner", "corr", "WRONG_PREV", "h".repeat(64), Instant.now(FIXED_CLOCK)));
        RepaymentAuditVerificationReport prevReport = service.verifyAuditTrailAndReconcile(TENANT_A, prevLoanId);
        assertThat(prevReport.chainIntact()).isFalse();
        assertThat(prevReport.brokenReason()).contains("previousHash mismatch");

        // Direct store guards: missing loan & concurrent duplicate idempotency key
        Instant now = Instant.now(FIXED_CLOCK);
        RepaymentAuditEntry dummyEntry = new RepaymentAuditEntry(
                UUID.randomUUID(), TENANT_A, loanId, 1L, RepaymentAuditTransitionType.REPAYMENT_APPLIED,
                RepaymentAuditOutcomeStatus.ACCEPTED, "idem-store-dup", "f".repeat(64), new BigDecimal("100.00"),
                new BigDecimal("50.00"), new BigDecimal("50.00"), new BigDecimal("950.00"), BigDecimal.ZERO,
                "AED", "owner", "corr", RepaymentAuditEntry.GENESIS_HASH, "a".repeat(64), now);
        RepaymentAuditOutboxEvent dummyOutbox = new RepaymentAuditOutboxEvent(
                UUID.randomUUID(), TENANT_A, loanId, RepaymentAuditOutboxEvent.EVENT_TYPE, "{}", now);
        RepaymentAuditReceipt dummyReceipt = new RepaymentAuditReceipt(
                UUID.randomUUID(), TENANT_A, loanId, "idem-store-dup",
                new BigDecimal("100.00"), new BigDecimal("50.00"), new BigDecimal("50.00"),
                new BigDecimal("950.00"), BigDecimal.ZERO, "AED", RepaymentLedgerStatus.ACTIVE,
                2L, false, dummyEntry, dummyOutbox);
        StoredRepaymentAuditIdempotency idemRecord =
                new StoredRepaymentAuditIdempotency("idem-store-dup", "f".repeat(64), dummyReceipt);

        RepaymentAuditLedgerState missingState = new RepaymentAuditLedgerState(
                TENANT_A, missingLoanId, "AED", new BigDecimal("1000.00"), new BigDecimal("1000.00"),
                new BigDecimal("50.00"), BigDecimal.ZERO, BigDecimal.ZERO,
                RepaymentLedgerStatus.ACTIVE, 1L, 1L, "a".repeat(64), List.of(validInst));
        assertThatThrownBy(() -> store.commitAuditedTransitionAtomically(
                missingState, 0L, idemRecord, dummyEntry, dummyOutbox))
                .isInstanceOf(SecurityException.class);

        RepaymentAuditLedgerState nextState = new RepaymentAuditLedgerState(
                TENANT_A, loanId, "AED", new BigDecimal("1000.00"), BigDecimal.ZERO,
                new BigDecimal("50.00"), new BigDecimal("1000.00"), new BigDecimal("50.00"),
                RepaymentLedgerStatus.PAID_OFF, 2L, 1L, "a".repeat(64), List.of(paidInst));
        store.commitAuditedTransitionAtomically(nextState, 1L, idemRecord, dummyEntry, dummyOutbox);

        UUID secondLoanId = UUID.randomUUID();
        store.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, secondLoanId, "AED", new BigDecimal("1000.00"), new BigDecimal("1000.00"),
                new BigDecimal("50.00"), BigDecimal.ZERO, BigDecimal.ZERO,
                RepaymentLedgerStatus.ACTIVE, 0L, 0L, RepaymentAuditEntry.GENESIS_HASH, List.of(validInst)));
        RepaymentAuditLedgerState secondNext = new RepaymentAuditLedgerState(
                TENANT_A, secondLoanId, "AED", new BigDecimal("1000.00"), new BigDecimal("1000.00"),
                new BigDecimal("50.00"), BigDecimal.ZERO, BigDecimal.ZERO,
                RepaymentLedgerStatus.ACTIVE, 1L, 1L, "a".repeat(64), List.of(validInst));
        assertThatThrownBy(() -> store.commitAuditedTransitionAtomically(
                secondNext, 0L, idemRecord, dummyEntry, dummyOutbox))
                .isInstanceOf(RepaymentAuditConflictException.class);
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
                Path.of("lending-runtime/src/main/resources/db/migration/V185__lend_repayment_reconciliation_audit_trail_rls.sql"),
                Path.of("src/main/resources/db/migration/V185__lend_repayment_reconciliation_audit_trail_rls.sql"))) {
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IOException("Unable to locate V185__lend_repayment_reconciliation_audit_trail_rls.sql");
    }
}
