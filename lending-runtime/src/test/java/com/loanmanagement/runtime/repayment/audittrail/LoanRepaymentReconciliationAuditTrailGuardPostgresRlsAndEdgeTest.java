package com.loanmanagement.runtime.repayment.audittrail;

import com.loanmanagement.runtime.repayment.audit.InMemoryRepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditEntry;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;
import com.loanmanagement.runtime.repayment.audit.RepaymentBalanceDriftException;
import com.loanmanagement.runtime.repayment.audit.RepaymentLedgerStatus;
import com.loanmanagement.runtime.repayment.audit.RepaymentReconciliationAuditTrailService;
import com.loanmanagement.runtime.repayment.audit.RepaymentScheduleInstallment;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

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
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real PostgreSQL 17 FORCE RLS, allocation conservation CHECK, retention lock CHECK, and
 * append-only trigger verification for V200__lend_repayment_reconciliation_audit_trail_guard_rls.sql,
 * plus comprehensive edge-guard and tamper-detection branch coverage for ELMS-200.
 */
class LoanRepaymentReconciliationAuditTrailGuardPostgresRlsAndEdgeTest {

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Instant BASE_TIME = Instant.parse("2027-01-02T09:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(BASE_TIME, ZoneOffset.UTC);

    @Test
    void postgres17EnforcesForceRlsCheckConstraintsAndAppendOnlyTriggersAcrossAllThreeTables() throws Exception {
        String migrationSql = Files.readString(resolveMigrationPath());
        UUID loanId = UUID.randomUUID();
        UUID recordId = UUID.randomUUID();
        UUID checkpointId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();
        String hash64 = "a".repeat(64);
        String digestBefore = "b".repeat(64);
        String digestAfter = "c".repeat(64);

        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))) {
            postgres.start();

            try (Connection conn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                try (Statement st = conn.createStatement()) {
                    st.execute(migrationSql);
                    st.execute("CREATE ROLE elms200_rls_app NOLOGIN NOSUPERUSER NOBYPASSRLS");
                    st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON "
                            + "loan_repayment_audit_trail_records, "
                            + "loan_repayment_audit_trail_checkpoints, "
                            + "loan_repayment_audit_trail_outbox "
                            + "TO elms200_rls_app");
                }

                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms200_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_A + "', true)");
                }

                // 1. Valid REPAYMENT_ALLOCATED record succeeds
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_audit_trail_records ("
                                + "tenant_id, id, loan_id, trail_sequence, transition_type, idempotency_key, "
                                + "payload_fingerprint, payment_amount, principal_applied, interest_applied, "
                                + "remaining_principal_before, remaining_principal_after, "
                                + "remaining_interest_before, remaining_interest_after, "
                                + "schedule_digest_before, schedule_digest_after, "
                                + "ledger_version_before, ledger_version_after, currency, actor_role, "
                                + "correlation_id, previous_hash, record_hash) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 1, 'REPAYMENT_ALLOCATED', 'idem-pg-200-1', "
                                + "?, 4300.00, 4000.00, 300.00, 12000.00, 8000.00, 600.00, 300.00, "
                                + "?, ?, 0, 1, 'AED', 'owner', 'corr-pg-1', 'GENESIS', ?)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, recordId.toString());
                    ps.setString(3, loanId.toString());
                    ps.setString(4, hash64);
                    ps.setString(5, digestBefore);
                    ps.setString(6, digestAfter);
                    ps.setString(7, hash64);
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                // 2. Violating principal conservation CHECK is rejected by DB
                var spDrift = conn.setSavepoint("trail_drift");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_repayment_audit_trail_records ("
                                    + "tenant_id, id, loan_id, trail_sequence, transition_type, idempotency_key, "
                                    + "payload_fingerprint, payment_amount, principal_applied, interest_applied, "
                                    + "remaining_principal_before, remaining_principal_after, "
                                    + "remaining_interest_before, remaining_interest_after, "
                                    + "schedule_digest_before, schedule_digest_after, "
                                    + "ledger_version_before, ledger_version_after, currency, actor_role, "
                                    + "correlation_id, previous_hash, record_hash) "
                                    + "VALUES (?::uuid, ?::uuid, ?::uuid, 2, 'REPAYMENT_ALLOCATED', 'idem-pg-drift', "
                                    + "?, 4300.00, 4000.00, 300.00, 8000.00, 3900.00, 300.00, 0.00, "
                                    + "?, ?, 1, 2, 'AED', 'owner', 'corr-drift', ?, ?)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.setString(3, loanId.toString());
                        ps.setString(4, hash64);
                        ps.setString(5, digestAfter);
                        ps.setString(6, digestBefore);
                        ps.setString(7, hash64);
                        ps.setString(8, hash64);
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spDrift);

                // 3. Duplicate (tenant_id, loan_id, trail_sequence) rejected by UNIQUE
                var spDupSeq = conn.setSavepoint("dup_seq");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_repayment_audit_trail_records ("
                                    + "tenant_id, id, loan_id, trail_sequence, transition_type, idempotency_key, "
                                    + "payload_fingerprint, payment_amount, principal_applied, interest_applied, "
                                    + "remaining_principal_before, remaining_principal_after, "
                                    + "remaining_interest_before, remaining_interest_after, "
                                    + "schedule_digest_before, schedule_digest_after, "
                                    + "ledger_version_before, ledger_version_after, currency, actor_role, "
                                    + "correlation_id, previous_hash, record_hash) "
                                    + "VALUES (?::uuid, ?::uuid, ?::uuid, 1, 'REPAYMENT_REPLAY_ATTESTED', 'idem-dup', "
                                    + "?, 4300.00, 0.00, 0.00, 8000.00, 8000.00, 300.00, 300.00, "
                                    + "?, ?, 1, 2, 'AED', 'owner', 'corr-dup', ?, ?)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.setString(3, loanId.toString());
                        ps.setString(4, hash64);
                        ps.setString(5, digestAfter);
                        ps.setString(6, digestAfter);
                        ps.setString(7, hash64);
                        ps.setString(8, hash64);
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spDupSeq);

                // 4. Append-only trigger rejects UPDATE and DELETE on records table
                var spUpdRec = conn.setSavepoint("upd_rec");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE loan_repayment_audit_trail_records SET correlation_id = 'tampered' "
                                    + "WHERE id = ?::uuid")) {
                        ps.setString(1, recordId.toString());
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spUpdRec);

                var spDelRec = conn.setSavepoint("del_rec");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "DELETE FROM loan_repayment_audit_trail_records WHERE id = ?::uuid")) {
                        ps.setString(1, recordId.toString());
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spDelRec);

                // 5. Valid checkpoint succeeds; retention_locked_until <= sealed_at rejected; UPDATE/DELETE rejected
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_audit_trail_checkpoints ("
                                + "tenant_id, id, loan_id, checkpoint_number, from_sequence, to_sequence, "
                                + "checkpoint_root_hash, cumulative_principal_paid, cumulative_interest_paid, "
                                + "remaining_principal, remaining_interest, sealed_by_role, correlation_id, "
                                + "sealed_at, retention_locked_until) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 1, 1, 1, ?, 4000.00, 300.00, "
                                + "8000.00, 300.00, 'compliance-auditor', 'corr-cp-1', "
                                + "'2027-01-02T09:00:00Z'::timestamptz, '2034-01-01T09:00:00Z'::timestamptz)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, checkpointId.toString());
                    ps.setString(3, loanId.toString());
                    ps.setString(4, hash64);
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                var spBadLock = conn.setSavepoint("bad_lock");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_repayment_audit_trail_checkpoints ("
                                    + "tenant_id, id, loan_id, checkpoint_number, from_sequence, to_sequence, "
                                    + "checkpoint_root_hash, cumulative_principal_paid, cumulative_interest_paid, "
                                    + "remaining_principal, remaining_interest, sealed_by_role, correlation_id, "
                                    + "sealed_at, retention_locked_until) "
                                    + "VALUES (?::uuid, ?::uuid, ?::uuid, 2, 2, 2, ?, 4000.00, 300.00, "
                                    + "8000.00, 300.00, 'compliance-auditor', 'corr-cp-bad', "
                                    + "'2027-01-02T09:00:00Z'::timestamptz, '2027-01-02T09:00:00Z'::timestamptz)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.setString(3, loanId.toString());
                        ps.setString(4, hash64);
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spBadLock);

                var spUpdCp = conn.setSavepoint("upd_cp");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE loan_repayment_audit_trail_checkpoints SET correlation_id = 'tampered' "
                                    + "WHERE id = ?::uuid")) {
                        ps.setString(1, checkpointId.toString());
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spUpdCp);

                // 6. Outbox insert under TENANT_A succeeds
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_audit_trail_outbox "
                                + "(tenant_id, id, loan_id, payload) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, '{\"ok\":true}'::jsonb)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, outboxId.toString());
                    ps.setString(3, loanId.toString());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                // 7. Tenant A sees 1 row in each table
                assertThat(countRows(conn, "loan_repayment_audit_trail_records")).isEqualTo(1);
                assertThat(countRows(conn, "loan_repayment_audit_trail_checkpoints")).isEqualTo(1);
                assertThat(countRows(conn, "loan_repayment_audit_trail_outbox")).isEqualTo(1);

                // 8. Switching to Tenant B sees 0 rows and cannot insert under Tenant A
                try (Statement st = conn.createStatement()) {
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_B + "', true)");
                }
                assertThat(countRows(conn, "loan_repayment_audit_trail_records")).isZero();
                assertThat(countRows(conn, "loan_repayment_audit_trail_checkpoints")).isZero();
                assertThat(countRows(conn, "loan_repayment_audit_trail_outbox")).isZero();

                var spCrossInsert = conn.setSavepoint("cross_insert");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_repayment_audit_trail_outbox "
                                    + "(tenant_id, id, loan_id, payload) "
                                    + "VALUES (?::uuid, ?::uuid, ?::uuid, '{\"cross\":true}'::jsonb)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.setString(3, loanId.toString());
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spCrossInsert);

                // 9. Clearing tenant setting fails closed (0 rows visible)
                try (Statement st = conn.createStatement()) {
                    st.execute("SELECT set_config('app.current_tenant', '', true)");
                }
                assertThat(countRows(conn, "loan_repayment_audit_trail_records")).isZero();
                assertThat(countRows(conn, "loan_repayment_audit_trail_checkpoints")).isZero();
                assertThat(countRows(conn, "loan_repayment_audit_trail_outbox")).isZero();

                conn.commit();
            }
        }
    }

    @Test
    void coversPolicyRecordCheckpointStoreTamperAndScheduleInvariantEdgeBranches() {
        // Policy validation guards
        assertThatThrownBy(() -> new RepaymentAuditTrailPolicy(0, 64, 64, Set.of("owner")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditTrailPolicy(40000, 64, 64, Set.of("owner")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditTrailPolicy(30, 8, 64, Set.of("owner")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditTrailPolicy(30, 64, 300, Set.of("owner")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditTrailPolicy(30, 64, 64, Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditTrailPolicy(30, 64, 64, Set.of("  ")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(RepaymentAuditTrailPolicy.defaults().isActorRoleAllowed(null)).isFalse();

        // Record & checkpoint & outbox & exception constructor guards
        UUID loanId = UUID.randomUUID();
        String hash64 = "a".repeat(64);
        assertThatThrownBy(() -> new RepaymentAuditTrailRecord(
                UUID.randomUUID(), TENANT_A, loanId, 0L, RepaymentAuditTrailTransitionType.REPAYMENT_ALLOCATED,
                "k", hash64, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO,
                hash64, hash64, 0L, 1L, "AED", "owner", "c", "GENESIS", hash64, BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditTrailRecord(
                UUID.randomUUID(), TENANT_A, loanId, 1L, RepaymentAuditTrailTransitionType.REPAYMENT_ALLOCATED,
                " ", hash64, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO,
                hash64, hash64, 0L, 1L, "AED", "owner", "c", "GENESIS", hash64, BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditTrailRecord(
                UUID.randomUUID(), TENANT_A, loanId, 1L, RepaymentAuditTrailTransitionType.REPAYMENT_ALLOCATED,
                "k", " ", BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO,
                hash64, hash64, 0L, 1L, "AED", "owner", "c", "GENESIS", hash64, BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditTrailRecord(
                UUID.randomUUID(), TENANT_A, loanId, 1L, RepaymentAuditTrailTransitionType.REPAYMENT_ALLOCATED,
                "k", hash64, new BigDecimal("-1.00"), BigDecimal.ONE, BigDecimal.ZERO,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO,
                hash64, hash64, 0L, 1L, "AED", "owner", "c", "GENESIS", hash64, BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditTrailRecord(
                UUID.randomUUID(), TENANT_A, loanId, 1L, RepaymentAuditTrailTransitionType.REPAYMENT_ALLOCATED,
                "k", hash64, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO,
                " ", hash64, 0L, 1L, "AED", "owner", "c", "GENESIS", hash64, BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditTrailRecord(
                UUID.randomUUID(), TENANT_A, loanId, 1L, RepaymentAuditTrailTransitionType.REPAYMENT_ALLOCATED,
                "k", hash64, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO,
                hash64, " ", 0L, 1L, "AED", "owner", "c", "GENESIS", hash64, BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditTrailRecord(
                UUID.randomUUID(), TENANT_A, loanId, 1L, RepaymentAuditTrailTransitionType.REPAYMENT_ALLOCATED,
                "k", hash64, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO,
                hash64, hash64, -1L, 1L, "AED", "owner", "c", "GENESIS", hash64, BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditTrailRecord(
                UUID.randomUUID(), TENANT_A, loanId, 1L, RepaymentAuditTrailTransitionType.REPAYMENT_ALLOCATED,
                "k", hash64, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO,
                hash64, hash64, 0L, 1L, "ae", "owner", "c", "GENESIS", hash64, BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditTrailRecord(
                UUID.randomUUID(), TENANT_A, loanId, 1L, RepaymentAuditTrailTransitionType.REPAYMENT_ALLOCATED,
                "k", hash64, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO,
                hash64, hash64, 0L, 1L, "AED", " ", "c", "GENESIS", hash64, BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditTrailRecord(
                UUID.randomUUID(), TENANT_A, loanId, 1L, RepaymentAuditTrailTransitionType.REPAYMENT_ALLOCATED,
                "k", hash64, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO,
                hash64, hash64, 0L, 1L, "AED", "owner", " ", "GENESIS", hash64, BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditTrailRecord(
                UUID.randomUUID(), TENANT_A, loanId, 1L, RepaymentAuditTrailTransitionType.REPAYMENT_ALLOCATED,
                "k", hash64, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO,
                hash64, hash64, 0L, 1L, "AED", "owner", "c", " ", hash64, BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditTrailRecord(
                UUID.randomUUID(), TENANT_A, loanId, 1L, RepaymentAuditTrailTransitionType.REPAYMENT_ALLOCATED,
                "k", hash64, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ZERO,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO,
                hash64, hash64, 0L, 1L, "AED", "owner", "c", "GENESIS", "short", BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new RepaymentAuditCheckpoint(
                UUID.randomUUID(), TENANT_A, loanId, 0L, 1L, 1L, hash64,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ZERO,
                "compliance-auditor", "c", BASE_TIME, BASE_TIME.plus(Duration.ofDays(1))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditCheckpoint(
                UUID.randomUUID(), TENANT_A, loanId, 1L, 2L, 1L, hash64,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ZERO,
                "compliance-auditor", "c", BASE_TIME, BASE_TIME.plus(Duration.ofDays(1))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditCheckpoint(
                UUID.randomUUID(), TENANT_A, loanId, 1L, 1L, 1L, "bad",
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ZERO,
                "compliance-auditor", "c", BASE_TIME, BASE_TIME.plus(Duration.ofDays(1))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditCheckpoint(
                UUID.randomUUID(), TENANT_A, loanId, 1L, 1L, 1L, hash64,
                new BigDecimal("-1.00"), BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ZERO,
                "compliance-auditor", "c", BASE_TIME, BASE_TIME.plus(Duration.ofDays(1))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditCheckpoint(
                UUID.randomUUID(), TENANT_A, loanId, 1L, 1L, 1L, hash64,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ZERO,
                " ", "c", BASE_TIME, BASE_TIME.plus(Duration.ofDays(1))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditCheckpoint(
                UUID.randomUUID(), TENANT_A, loanId, 1L, 1L, 1L, hash64,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ZERO,
                "compliance-auditor", " ", BASE_TIME, BASE_TIME.plus(Duration.ofDays(1))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditCheckpoint(
                UUID.randomUUID(), TENANT_A, loanId, 1L, 1L, 1L, hash64,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.TEN, BigDecimal.ZERO,
                "compliance-auditor", "c", BASE_TIME, BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RepaymentAuditCheckpoint.computeCheckpointRootHash(
                TENANT_A, loanId, 1L, 1L, 1L, List.of()))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new RepaymentAuditTrailOutboxEvent(
                UUID.randomUUID(), TENANT_A, loanId, " ", "{}", BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentAuditTrailOutboxEvent(
                UUID.randomUUID(), TENANT_A, loanId, RepaymentAuditTrailOutboxEvent.EVENT_TYPE, " ", BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);

        RepaymentAuditTrailIntegrityException integrityEx =
                new RepaymentAuditTrailIntegrityException("CODE_1", "broken");
        assertThat(integrityEx.reasonCode()).isEqualTo("CODE_1");

        // Service edge guards: policy key/corr bounds, unknown loan, checkpoint tampering, sealing corrupted trail
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentAuditTrailStore trailStore = new InMemoryRepaymentAuditTrailStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, FIXED_CLOCK);
        RepaymentAuditTrailPolicy tightPolicy = new RepaymentAuditTrailPolicy(30, 16, 16, Set.of("owner", "compliance-auditor"));
        RepaymentReconciliationAuditTrailGuardService service = new RepaymentReconciliationAuditTrailGuardService(
                auditService, auditStore, trailStore, tightPolicy, FIXED_CLOCK
        );

        UUID unknownLoan = UUID.randomUUID();
        assertThatThrownBy(() -> service.executeAndRecordAuditTrail(new RepaymentAuditRequest(
                TENANT_A, unknownLoan, "key-exceeds-16-chars-limit", new BigDecimal("100.00"),
                "AED", "owner", "corr-1", 0L)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.executeAndRecordAuditTrail(new RepaymentAuditRequest(
                TENANT_A, unknownLoan, "key-ok-1", new BigDecimal("100.00"),
                "AED", "owner", "corr-exceeds-16-chars-limit", 0L)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.executeAndRecordAuditTrail(new RepaymentAuditRequest(
                TENANT_A, unknownLoan, "key-ok-1", new BigDecimal("100.00"),
                "AED", "owner", "corr-1", 0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Loan not found");
        assertThatThrownBy(() -> service.sealAuditCheckpoint(TENANT_A, unknownLoan, "bad-role", "corr-1"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.sealAuditCheckpoint(TENANT_A, unknownLoan, "owner", " "))
                .isInstanceOf(IllegalArgumentException.class);

        // Seed valid loan, execute repayment, seal checkpoint, inspect findAuditTrail/findCheckpoints/store helpers
        auditStore.seedLoan(sampleLoan(TENANT_A, loanId));
        service.executeAndRecordAuditTrail(new RepaymentAuditRequest(
                TENANT_A, loanId, "key-ok-2", new BigDecimal("4300.00"),
                "AED", "owner", "corr-2", 0L
        ));
        RepaymentAuditCheckpoint cp1 = service.sealAuditCheckpoint(TENANT_A, loanId, "compliance-auditor", "corr-seal");
        assertThat(service.findAuditTrail(TENANT_A, loanId)).hasSize(2);
        assertThat(service.findCheckpoints(TENANT_A, loanId)).hasSize(1);
        assertThat(trailStore.totalOutboxCount()).isEqualTo(2);
        assertThat(trailStore.immutableOutboxSnapshot(TENANT_A)).hasSize(2);

        // Tamper checkpoint root hash -> verifyComplianceAuditTrail reports checkpointsIntact=false
        RepaymentAuditCheckpoint badRootCp = new RepaymentAuditCheckpoint(
                cp1.checkpointId(), cp1.tenantId(), cp1.loanId(), cp1.checkpointNumber(),
                cp1.fromSequence(), cp1.toSequence(), "f".repeat(64),
                cp1.cumulativePrincipalPaid(), cp1.cumulativeInterestPaid(),
                cp1.remainingPrincipal(), cp1.remainingInterest(),
                cp1.sealedByRole(), cp1.correlationId(), cp1.sealedAt(), cp1.retentionLockedUntil()
        );
        trailStore.replaceCheckpointForTamperTest(TENANT_A, loanId, 0, badRootCp);
        RepaymentAuditTrailVerificationReport badCpReport = service.verifyComplianceAuditTrail(TENANT_A, loanId);
        assertThat(badCpReport.checkpointsIntact()).isFalse();
        assertThat(badCpReport.fullyVerified()).isFalse();
        assertThat(badCpReport.failureReason()).contains("checkpoint root hash mismatch");

        // Attempting to seal a second checkpoint after corruption fails closed with RepaymentAuditTrailIntegrityException
        service.executeAndRecordAuditTrail(new RepaymentAuditRequest(
                TENANT_A, loanId, "key-ok-3", new BigDecimal("4200.00"),
                "AED", "owner", "corr-3", 1L
        ));
        assertThatThrownBy(() -> service.sealAuditCheckpoint(TENANT_A, loanId, "compliance-auditor", "corr-seal-2"))
                .isInstanceOf(RepaymentAuditTrailIntegrityException.class)
                .hasMessageContaining("AUDIT_TRAIL_INTEGRITY_VIOLATION");

        // Store non-monotonic and tamper bounds guards
        RepaymentAuditTrailRecord validRec = trailStore.findTrailRecords(TENANT_A, loanId).get(0);
        RepaymentAuditTrailOutboxEvent validOutbox = trailStore.findOutboxEvents(TENANT_A).get(0);
        assertThatThrownBy(() -> trailStore.appendTrailRecordAtomically(validRec, validOutbox))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> trailStore.replaceRecordForTamperTest(TENANT_A, loanId, 99, validRec))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> trailStore.replaceCheckpointForTamperTest(TENANT_A, loanId, 99, cp1))
                .isInstanceOf(IllegalArgumentException.class);

        // Schedule invariant drift branches (scheduledPrincipal, scheduledInterest, paidPrincipal, paidInterest, remainingPrincipal)
        assertScheduleDriftRejected(service, auditStore, new RepaymentAuditLedgerState(
                TENANT_A, UUID.randomUUID(), "AED",
                new BigDecimal("1000.00"), new BigDecimal("1000.00"), new BigDecimal("100.00"),
                BigDecimal.ZERO, BigDecimal.ZERO, RepaymentLedgerStatus.ACTIVE,
                0L, 0L, RepaymentAuditEntry.GENESIS_HASH,
                List.of(new RepaymentScheduleInstallment(1, new BigDecimal("900.00"), new BigDecimal("100.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO))
        ));
        assertScheduleDriftRejected(service, auditStore, new RepaymentAuditLedgerState(
                TENANT_A, UUID.randomUUID(), "AED",
                new BigDecimal("1000.00"), new BigDecimal("1000.00"), new BigDecimal("100.00"),
                BigDecimal.ZERO, BigDecimal.ZERO, RepaymentLedgerStatus.ACTIVE,
                0L, 0L, RepaymentAuditEntry.GENESIS_HASH,
                List.of(new RepaymentScheduleInstallment(1, new BigDecimal("1000.00"), new BigDecimal("50.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO))
        ));
        assertScheduleDriftRejected(service, auditStore, new RepaymentAuditLedgerState(
                TENANT_A, UUID.randomUUID(), "AED",
                new BigDecimal("1000.00"), new BigDecimal("500.00"), new BigDecimal("100.00"),
                new BigDecimal("500.00"), BigDecimal.ZERO, RepaymentLedgerStatus.ACTIVE,
                0L, 0L, RepaymentAuditEntry.GENESIS_HASH,
                List.of(new RepaymentScheduleInstallment(1, new BigDecimal("1000.00"), new BigDecimal("100.00"),
                        new BigDecimal("400.00"), BigDecimal.ZERO))
        ));
        assertScheduleDriftRejected(service, auditStore, new RepaymentAuditLedgerState(
                TENANT_A, UUID.randomUUID(), "AED",
                new BigDecimal("1000.00"), new BigDecimal("1000.00"), new BigDecimal("100.00"),
                BigDecimal.ZERO, new BigDecimal("50.00"), RepaymentLedgerStatus.ACTIVE,
                0L, 0L, RepaymentAuditEntry.GENESIS_HASH,
                List.of(new RepaymentScheduleInstallment(1, new BigDecimal("1000.00"), new BigDecimal("100.00"),
                        BigDecimal.ZERO, new BigDecimal("10.00")))
        ));
    }

    private static void assertScheduleDriftRejected(
            RepaymentReconciliationAuditTrailGuardService service,
            InMemoryRepaymentAuditStore auditStore,
            RepaymentAuditLedgerState drifted
    ) {
        auditStore.seedLoan(drifted);
        assertThatThrownBy(() -> service.executeAndRecordAuditTrail(new RepaymentAuditRequest(
                TENANT_A, drifted.loanId(), "key-drift-1", new BigDecimal("100.00"),
                "AED", "owner", "corr-drift", 0L)))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("PRE_REPAYMENT_BALANCE_DRIFT");
    }

    private static RepaymentAuditLedgerState sampleLoan(UUID tenantId, UUID loanId) {
        List<RepaymentScheduleInstallment> installments = List.of(
                new RepaymentScheduleInstallment(1, new BigDecimal("4000.00"), new BigDecimal("300.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO),
                new RepaymentScheduleInstallment(2, new BigDecimal("4000.00"), new BigDecimal("200.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO),
                new RepaymentScheduleInstallment(3, new BigDecimal("4000.00"), new BigDecimal("100.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO)
        );
        return new RepaymentAuditLedgerState(
                tenantId, loanId, "AED",
                new BigDecimal("12000.00"), new BigDecimal("12000.00"), new BigDecimal("600.00"),
                BigDecimal.ZERO, BigDecimal.ZERO, RepaymentLedgerStatus.ACTIVE,
                0L, 0L, RepaymentAuditEntry.GENESIS_HASH, installments
        );
    }

    private static int countRows(Connection conn, String tableName) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + tableName)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static Path resolveMigrationPath() {
        String rel = "lending-runtime/src/main/resources/db/migration/"
                + "V200__lend_repayment_reconciliation_audit_trail_guard_rls.sql";
        for (Path root : List.of(Path.of("."), Path.of(".."), Path.of("../.."))) {
            Path candidate = root.resolve(rel).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        return Path.of(rel);
    }
}
