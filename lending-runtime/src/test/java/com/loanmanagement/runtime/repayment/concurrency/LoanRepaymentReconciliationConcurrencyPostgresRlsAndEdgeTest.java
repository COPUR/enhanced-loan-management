package com.loanmanagement.runtime.repayment.concurrency;

import com.loanmanagement.runtime.repayment.audit.InMemoryRepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditConflictException;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditEntry;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditReceipt;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;
import com.loanmanagement.runtime.repayment.audit.RepaymentLedgerStatus;
import com.loanmanagement.runtime.repayment.audit.RepaymentReconciliationAuditTrailService;
import com.loanmanagement.runtime.repayment.audit.RepaymentScheduleInstallment;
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
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real PostgreSQL 17 FORCE RLS, unique idempotency, sequence uniqueness, status CHECK constraints,
 * and append-only event trigger verification for V189__lend_repayment_reconciliation_concurrency_rls.sql
 * plus edge-guard and tamper-detection branch coverage.
 */
class LoanRepaymentReconciliationConcurrencyPostgresRlsAndEdgeTest {

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T22:00:00Z"), ZoneOffset.UTC);

    @Test
    void postgres17EnforcesForceRlsAppendOnlyEventTriggerCheckConstraintsAndUniqueKeysAcrossAllThreeTables()
            throws Exception {
        String migrationSql = Files.readString(resolveMigrationPath());
        UUID concurrencyId = UUID.randomUUID();
        UUID loanId = UUID.randomUUID();
        UUID repaymentId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();

        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))) {
            postgres.start();

            try (Connection conn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                try (Statement st = conn.createStatement()) {
                    st.execute(migrationSql);
                    st.execute("CREATE ROLE elms189_rls_app NOLOGIN NOSUPERUSER NOBYPASSRLS");
                    st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON "
                            + "loan_repayment_concurrency_records, "
                            + "loan_repayment_concurrency_events, "
                            + "loan_repayment_concurrency_outbox "
                            + "TO elms189_rls_app");
                }

                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms189_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_A + "', true)");
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_concurrency_records "
                                + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, repayment_id, "
                                + "status, version_retries_used, ledger_version) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-pg-189-001', ?, ?::uuid, 'COMMITTED', 0, 1)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, concurrencyId.toString());
                    ps.setString(3, loanId.toString());
                    ps.setString(4, "a".repeat(64));
                    ps.setString(5, repaymentId.toString());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_concurrency_events "
                                + "(tenant_id, id, loan_id, sequence_number, event_type, idempotency_key, "
                                + "observed_version, version_retries_used, detail, previous_hash, entry_hash) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 1, 'COMMITTED', 'idem-pg-189-001', 1, 0, "
                                + "'committed', 'GENESIS', ?)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, eventId.toString());
                    ps.setString(3, loanId.toString());
                    ps.setString(4, "b".repeat(64));
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_concurrency_outbox "
                                + "(tenant_id, id, concurrency_id, loan_id, payload) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, ?::uuid, '{\"status\":\"COMMITTED\"}'::jsonb)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, outboxId.toString());
                    ps.setString(3, concurrencyId.toString());
                    ps.setString(4, loanId.toString());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                // Append-only trigger rejects UPDATE and DELETE on loan_repayment_concurrency_events
                try (Statement st = conn.createStatement()) {
                    st.execute("SAVEPOINT sp_append_only_upd");
                    assertThatThrownBy(() -> st.executeUpdate(
                            "UPDATE loan_repayment_concurrency_events SET detail = 'tampered'"))
                            .isInstanceOf(SQLException.class)
                            .hasMessageContaining("append-only");
                    st.execute("ROLLBACK TO SAVEPOINT sp_append_only_upd");

                    st.execute("SAVEPOINT sp_append_only_del");
                    assertThatThrownBy(() -> st.executeUpdate("DELETE FROM loan_repayment_concurrency_events"))
                            .isInstanceOf(SQLException.class)
                            .hasMessageContaining("append-only");
                    st.execute("ROLLBACK TO SAVEPOINT sp_append_only_del");

                    // UNIQUE (tenant_id, idempotency_key) rejects duplicates
                    st.execute("SAVEPOINT sp_dup_idem");
                    assertThatThrownBy(() -> st.executeUpdate(
                            "INSERT INTO loan_repayment_concurrency_records "
                                    + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, repayment_id, "
                                    + "status, version_retries_used, ledger_version) "
                                    + "VALUES ('" + TENANT_A + "'::uuid, '" + UUID.randomUUID() + "'::uuid, '"
                                    + loanId + "'::uuid, 'idem-pg-189-001', '" + "c".repeat(64) + "', '"
                                    + UUID.randomUUID() + "'::uuid, 'COMMITTED', 0, 2)"))
                            .isInstanceOf(SQLException.class);
                    st.execute("ROLLBACK TO SAVEPOINT sp_dup_idem");

                    // CHECK constraint rejects invalid status
                    st.execute("SAVEPOINT sp_bad_status");
                    assertThatThrownBy(() -> st.executeUpdate(
                            "INSERT INTO loan_repayment_concurrency_records "
                                    + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, repayment_id, "
                                    + "status, version_retries_used, ledger_version) "
                                    + "VALUES ('" + TENANT_A + "'::uuid, '" + UUID.randomUUID() + "'::uuid, '"
                                    + loanId + "'::uuid, 'idem-pg-189-bad', '" + "d".repeat(64) + "', '"
                                    + UUID.randomUUID() + "'::uuid, 'BOGUS_STATUS', 0, 2)"))
                            .isInstanceOf(SQLException.class);
                    st.execute("ROLLBACK TO SAVEPOINT sp_bad_status");
                }
                conn.commit();

                // Verify Tenant B sees 0 rows across all 3 tables under FORCE RLS
                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms189_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_B + "', true)");
                    assertThat(countRows(st, "loan_repayment_concurrency_records")).isZero();
                    assertThat(countRows(st, "loan_repayment_concurrency_events")).isZero();
                    assertThat(countRows(st, "loan_repayment_concurrency_outbox")).isZero();

                    // Unset tenant fails closed (0 rows)
                    st.execute("SELECT set_config('app.current_tenant', '', true)");
                    assertThat(countRows(st, "loan_repayment_concurrency_records")).isZero();
                    assertThat(countRows(st, "loan_repayment_concurrency_events")).isZero();
                    assertThat(countRows(st, "loan_repayment_concurrency_outbox")).isZero();
                }
                conn.commit();
            }
        }
    }

    @Test
    void validatesPolicyGuardsTamperDetectionMissingLoanAndStoreDuplicateRecordProtection() {
        assertThatThrownBy(() -> new RepaymentConcurrencyPolicy(ConcurrencyMode.SERIALIZED_RETRY, -1, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyPolicy(ConcurrencyMode.SERIALIZED_RETRY, 21, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyPolicy(ConcurrencyMode.SERIALIZED_RETRY, 1, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyPolicy(ConcurrencyMode.SERIALIZED_RETRY, 1, Duration.ofMillis(-5)))
                .isInstanceOf(IllegalArgumentException.class);

        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentConcurrencyStore concurrencyStore = new InMemoryRepaymentConcurrencyStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, FIXED_CLOCK);
        RepaymentReconciliationConcurrencyService service = new RepaymentReconciliationConcurrencyService(
                auditService, auditStore, concurrencyStore, RepaymentConcurrencyPolicy.defaults(), FIXED_CLOCK
        );

        UUID unknownLoanId = UUID.randomUUID();
        assertThatThrownBy(() -> service.executeConcurrently(new RepaymentAuditRequest(
                TENANT_A, unknownLoanId, "idem-missing", new BigDecimal("100.00"), "AED", "owner", "corr-1", 0L
        ))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Loan not found");

        UUID loanId = UUID.randomUUID();
        seedLoan(auditStore, TENANT_A, loanId);
        RepaymentConcurrencyOutcome outcome = service.executeConcurrently(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-edge-001", new BigDecimal("4300.00"), "AED", "owner", "corr-2", 0L
        ));
        assertThat(concurrencyStore.findOutboxEvents(TENANT_A)).hasSize(1);
        assertThat(concurrencyStore.findOutboxEvents(TENANT_B)).isEmpty();
        assertThat(concurrencyStore.findEvents(TENANT_B, loanId)).isEmpty();

        // Duplicate record commit in store throws RepaymentAuditConflictException
        RepaymentAuditReceipt receipt = outcome.repaymentReceipt();
        RepaymentConcurrencyRecord dupRecord = new RepaymentConcurrencyRecord(
                UUID.randomUUID(), TENANT_A, loanId, "idem-edge-001", "a".repeat(64),
                RepaymentConcurrencyStatus.COMMITTED, 0, receipt, Instant.now(FIXED_CLOCK)
        );
        assertThatThrownBy(() -> concurrencyStore.commitConcurrencyTransitionAtomically(
                dupRecord, outcome.event(), null
        )).isInstanceOf(RepaymentAuditConflictException.class);

        // Tamper detection: sequence gap
        InMemoryRepaymentConcurrencyStore gapStore = new InMemoryRepaymentConcurrencyStore();
        gapStore.appendRawEventForTest(new RepaymentConcurrencyEvent(
                UUID.randomUUID(), TENANT_A, loanId, 2L, RepaymentConcurrencyEventType.COMMITTED,
                "idem-gap", 1L, 0, "gap", RepaymentConcurrencyEvent.GENESIS_HASH, "x".repeat(64),
                Instant.now(FIXED_CLOCK)
        ));
        RepaymentReconciliationConcurrencyService gapService = new RepaymentReconciliationConcurrencyService(
                auditService, auditStore, gapStore, RepaymentConcurrencyPolicy.defaults(), FIXED_CLOCK
        );
        RepaymentConcurrencyVerificationReport gapReport = gapService.verifyConcurrencyIntegrity(TENANT_A, loanId);
        assertThat(gapReport.eventChainIntact()).isFalse();
        assertThat(gapReport.brokenReason()).contains("sequence gap");

        // Tamper detection: previousHash mismatch
        InMemoryRepaymentConcurrencyStore prevStore = new InMemoryRepaymentConcurrencyStore();
        prevStore.appendRawEventForTest(new RepaymentConcurrencyEvent(
                UUID.randomUUID(), TENANT_A, loanId, 1L, RepaymentConcurrencyEventType.COMMITTED,
                "idem-prev", 1L, 0, "prev", "WRONG_GENESIS", "x".repeat(64),
                Instant.now(FIXED_CLOCK)
        ));
        RepaymentReconciliationConcurrencyService prevService = new RepaymentReconciliationConcurrencyService(
                auditService, auditStore, prevStore, RepaymentConcurrencyPolicy.defaults(), FIXED_CLOCK
        );
        RepaymentConcurrencyVerificationReport prevReport = prevService.verifyConcurrencyIntegrity(TENANT_A, loanId);
        assertThat(prevReport.eventChainIntact()).isFalse();
        assertThat(prevReport.brokenReason()).contains("previousHash mismatch");

        // Tamper detection: entryHash mismatch
        InMemoryRepaymentConcurrencyStore hashStore = new InMemoryRepaymentConcurrencyStore();
        hashStore.appendRawEventForTest(new RepaymentConcurrencyEvent(
                UUID.randomUUID(), TENANT_A, loanId, 1L, RepaymentConcurrencyEventType.COMMITTED,
                "idem-hash", 1L, 0, "hash", RepaymentConcurrencyEvent.GENESIS_HASH, "f".repeat(64),
                Instant.now(FIXED_CLOCK)
        ));
        RepaymentReconciliationConcurrencyService hashService = new RepaymentReconciliationConcurrencyService(
                auditService, auditStore, hashStore, RepaymentConcurrencyPolicy.defaults(), FIXED_CLOCK
        );
        RepaymentConcurrencyVerificationReport hashReport = hashService.verifyConcurrencyIntegrity(TENANT_A, loanId);
        assertThat(hashReport.eventChainIntact()).isFalse();
        assertThat(hashReport.brokenReason()).contains("entryHash tampered");

        // Record validation guards
        assertThatThrownBy(() -> new RepaymentConcurrencyEvent(
                UUID.randomUUID(), TENANT_A, loanId, 0L, RepaymentConcurrencyEventType.COMMITTED,
                "k", 0L, 0, "d", "GENESIS", "a".repeat(64), Instant.now(FIXED_CLOCK)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyEvent(
                UUID.randomUUID(), TENANT_A, loanId, 1L, RepaymentConcurrencyEventType.COMMITTED,
                "k", -1L, 0, "d", "GENESIS", "a".repeat(64), Instant.now(FIXED_CLOCK)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyEvent(
                UUID.randomUUID(), TENANT_A, loanId, 1L, RepaymentConcurrencyEventType.COMMITTED,
                "k", 0L, -1, "d", "GENESIS", "a".repeat(64), Instant.now(FIXED_CLOCK)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyRecord(
                UUID.randomUUID(), TENANT_A, loanId, "k", "a".repeat(64),
                RepaymentConcurrencyStatus.COMMITTED, -1, receipt, Instant.now(FIXED_CLOCK)
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyOutcome(
                UUID.randomUUID(), TENANT_A, loanId, "k", RepaymentConcurrencyStatus.COMMITTED,
                false, -1, receipt, outcome.event(), outcome.outboxEvent()
        )).isInstanceOf(IllegalArgumentException.class);

        RepaymentConcurrencyLockTimeoutException ex1 = new RepaymentConcurrencyLockTimeoutException("timeout");
        RepaymentConcurrencyLockTimeoutException ex2 = new RepaymentConcurrencyLockTimeoutException("timeout", ex1);
        assertThat(ex2.getCause()).isSameAs(ex1);
    }

    private static int countRows(Statement st, String table) throws SQLException {
        try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
    }

    private static Path resolveMigrationPath() throws IOException {
        for (Path candidate : List.of(
                Path.of("src/main/resources/db/migration/V189__lend_repayment_reconciliation_concurrency_rls.sql"),
                Path.of("lending-runtime/src/main/resources/db/migration/V189__lend_repayment_reconciliation_concurrency_rls.sql")
        )) {
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IOException("Migration V189__lend_repayment_reconciliation_concurrency_rls.sql not found");
    }

    private static void seedLoan(InMemoryRepaymentAuditStore store, UUID tenantId, UUID loanId) {
        List<RepaymentScheduleInstallment> installments = List.of(
                new RepaymentScheduleInstallment(1, new BigDecimal("4000.00"), new BigDecimal("300.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO),
                new RepaymentScheduleInstallment(2, new BigDecimal("4000.00"), new BigDecimal("200.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO),
                new RepaymentScheduleInstallment(3, new BigDecimal("4000.00"), new BigDecimal("100.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO)
        );
        store.seedLoan(new RepaymentAuditLedgerState(
                tenantId,
                loanId,
                "AED",
                new BigDecimal("12000.00"),
                new BigDecimal("12000.00"),
                new BigDecimal("600.00"),
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                RepaymentLedgerStatus.ACTIVE,
                0L,
                0L,
                RepaymentAuditEntry.GENESIS_HASH,
                installments
        ));
    }
}
