package com.loanmanagement.runtime.disbursement.concurrency;

import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditEntry;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditLedgerState;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditOutboxEvent;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditRequest;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditStore;
import com.loanmanagement.runtime.disbursement.audit.InMemoryDisbursementAuditStore;
import com.loanmanagement.runtime.disbursement.audit.StoredAuditIdempotency;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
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
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real PostgreSQL 17 FORCE RLS + unique lease + CHECK constraints + append-only trigger verification
 * for V188__lend_disbursement_concurrency_guard_rls.sql plus edge-guard branch coverage.
 */
class LoanDisbursementConcurrencyPostgresRlsAndEdgeTest {

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T18:00:00Z"), ZoneOffset.UTC);

    @Test
    void postgres17EnforcesForceRlsUniqueLeaseCheckConstraintsAndAppendOnlyConcurrencyEvents() throws Exception {
        String migrationSql = Files.readString(resolveMigrationPath());
        UUID loanId = UUID.randomUUID();
        UUID leaseId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-30T18:00:00Z");

        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))) {
            postgres.start();

            try (Connection conn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                try (Statement st = conn.createStatement()) {
                    st.execute(migrationSql);
                    st.execute("CREATE ROLE elms188_rls_app NOLOGIN NOSUPERUSER NOBYPASSRLS");
                    st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON "
                            + "loan_disbursement_concurrency_leases, "
                            + "loan_disbursement_concurrency_events "
                            + "TO elms188_rls_app");
                }

                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms188_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_A + "', true)");
                }

                // 1. Valid lease and append-only event insert cleanly
                insertLease(conn, TENANT_A, leaseId, loanId, 1L, "corr-pg-188-001", now, now.plusSeconds(30), 0L);
                insertEvent(conn, TENANT_A, eventId, loanId, "idem-pg-188-001",
                        "EXECUTED_PRIMARY", 1L, 0L, 1L, "owner", "corr-pg-188-001", now);

                // 2. Duplicate (tenant_id, loan_id) lease rejected by UNIQUE constraint
                var spDupLease = conn.setSavepoint("dup_lease");
                assertThatThrownBy(() -> insertLease(conn, TENANT_A, UUID.randomUUID(), loanId,
                        2L, "corr-pg-188-002", now, now.plusSeconds(30), 0L))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spDupLease);

                // 3. Invalid outcome_code rejected by CHECK constraint
                var spBadOutcome = conn.setSavepoint("bad_outcome");
                assertThatThrownBy(() -> insertEvent(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-188-bad", "UNKNOWN_OUTCOME", 0L, 0L, 0L, "owner", "corr-bad", now))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadOutcome);

                // 4. Invalid lease window (expires <= acquired) rejected by CHECK constraint
                var spBadLeaseWindow = conn.setSavepoint("bad_lease_window");
                assertThatThrownBy(() -> insertLease(conn, TENANT_A, UUID.randomUUID(), UUID.randomUUID(),
                        1L, "corr-bad-win", now, now, 0L))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadLeaseWindow);

                // 5. Append-only trigger rejects UPDATE and DELETE on concurrency events
                var spUpdate = conn.setSavepoint("upd_event");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE loan_disbursement_concurrency_events SET outcome_code = 'REPLAYED_IDEMPOTENT' WHERE id = ?")) {
                        ps.setObject(1, eventId);
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spUpdate);

                var spDelete = conn.setSavepoint("del_event");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "DELETE FROM loan_disbursement_concurrency_events WHERE id = ?")) {
                        ps.setObject(1, eventId);
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spDelete);

                // 6. Cross-tenant RLS isolation: Tenant B sees 0 rows and cannot write Tenant A rows
                try (Statement st = conn.createStatement()) {
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_B + "', true)");
                }
                assertThat(countRows(conn, "loan_disbursement_concurrency_leases")).isZero();
                assertThat(countRows(conn, "loan_disbursement_concurrency_events")).isZero();

                var spCrossInsert = conn.setSavepoint("cross_tenant_ins");
                assertThatThrownBy(() -> insertEvent(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-188-cross", "CROSS_TENANT_ACCESS_DENIED", 0L, 0L, -1L, "owner", "corr-cross", now))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spCrossInsert);

                // 7. Missing tenant context fails closed (0 rows visible)
                try (Statement st = conn.createStatement()) {
                    st.execute("SELECT set_config('app.current_tenant', '', true)");
                }
                assertThat(countRows(conn, "loan_disbursement_concurrency_leases")).isZero();
                assertThat(countRows(conn, "loan_disbursement_concurrency_events")).isZero();

                conn.commit();
            }
        }
    }

    @Test
    void lockTimeoutInterruptedWaitPolicyBoundsUnknownLoanAndStoreOptimisticConflictAreHandledFailClosed() throws Exception {
        // Policy and receipt compact constructor guards
        assertThatThrownBy(() -> new DisbursementConcurrencyPolicy(0, 100L, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyPolicy(1, 0L, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyPolicy(1, 100L, -1))
                .isInstanceOf(IllegalArgumentException.class);

        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        DisbursementConcurrencyGuardService defaultService = new DisbursementConcurrencyGuardService(store, FIXED_CLOCK);

        // Unknown loan fails with IllegalArgumentException
        UUID unknownLoan = UUID.randomUUID();
        assertThatThrownBy(() -> defaultService.executeDisbursementConcurrently(new DisbursementAuditRequest(
                TENANT_A, unknownLoan, "idem-unknown", new BigDecimal("1000.00"), "AED", "owner", "corr-u", 0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Loan not found");
        assertThat(defaultService.findConcurrencyEvents(TENANT_A, unknownLoan)).isEmpty();

        // Lock acquisition timeout on same loan when bulkhead allows >= 2 workers
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new DisbursementAuditLedgerState(
                TENANT_A, loanId, new BigDecimal("12000.00"), "AED", false, 0L, 0L, DisbursementAuditEntry.GENESIS_HASH
        ));
        DisbursementConcurrencyGuardService shortLockService = new DisbursementConcurrencyGuardService(
                store,
                new DisbursementConcurrencyPolicy(4, 40L, 1),
                FIXED_CLOCK
        );
        CountDownLatch insideLock = new CountDownLatch(1);
        CountDownLatch releaseLock = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<DisbursementConcurrencyReceipt> holder = pool.submit(() ->
                    shortLockService.executeDisbursementConcurrentlyWithHook(
                            new DisbursementAuditRequest(
                                    TENANT_A, loanId, "idem-lock-holder",
                                    new BigDecimal("12000.00"), "AED", "owner", "corr-holder", 0L),
                            () -> {
                                insideLock.countDown();
                                try {
                                    releaseLock.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                    ));
            assertThat(insideLock.await(5, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> shortLockService.executeDisbursementConcurrently(
                    new DisbursementAuditRequest(
                            TENANT_A, loanId, "idem-lock-waiter",
                            new BigDecimal("12000.00"), "AED", "owner", "corr-waiter", 0L)))
                    .isInstanceOf(DisbursementConcurrencyException.class)
                    .satisfies(ex -> {
                        DisbursementConcurrencyException cex = (DisbursementConcurrencyException) ex;
                        assertThat(cex.reason()).isEqualTo(ConcurrencyConflictReason.LOCK_ACQUISITION_TIMEOUT);
                        assertThat(cex.tenantId()).isEqualTo(TENANT_A);
                        assertThat(cex.loanId()).isEqualTo(loanId);
                    });

            releaseLock.countDown();
            DisbursementConcurrencyReceipt receipt = holder.get(10, TimeUnit.SECONDS);
            assertThat(receipt.replayed()).isFalse();
            assertThat(receipt.optimisticRetries()).isZero();
            assertThatThrownBy(() -> new DisbursementConcurrencyReceipt(
                    receipt.auditReceipt(), DisbursementConcurrencyOutcome.EXECUTED_PRIMARY, 0L, 0))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new DisbursementConcurrencyReceipt(
                    receipt.auditReceipt(), DisbursementConcurrencyOutcome.EXECUTED_PRIMARY, 1L, -1))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally {
            releaseLock.countDown();
            pool.shutdownNow();
        }

        // Underlying store OptimisticLockingFailureException translated to STALE_OPTIMISTIC_VERSION
        UUID raceLoan = UUID.randomUUID();
        DisbursementAuditLedgerState initialState = new DisbursementAuditLedgerState(
                TENANT_A, raceLoan, new BigDecimal("5000.00"), "AED", false, 0L, 0L, DisbursementAuditEntry.GENESIS_HASH
        );
        DisbursementAuditStore optimisticConflictStore = new DisbursementAuditStore() {
            @Override
            public Optional<DisbursementAuditLedgerState> findLoan(UUID tenantId, UUID id) {
                return tenantId.equals(TENANT_A) && id.equals(raceLoan) ? Optional.of(initialState) : Optional.empty();
            }

            @Override
            public boolean existsLoanInAnyTenant(UUID id) {
                return id.equals(raceLoan);
            }

            @Override
            public Optional<StoredAuditIdempotency> findIdempotency(UUID tenantId, String idempotencyKey) {
                return Optional.empty();
            }

            @Override
            public DisbursementAuditLedgerState commitAuditedTransitionAtomically(
                    DisbursementAuditLedgerState updatedState,
                    long expectedVersion,
                    StoredAuditIdempotency idempotencyToStoreOrNull,
                    DisbursementAuditEntry auditEntry,
                    DisbursementAuditOutboxEvent outboxEvent
            ) {
                throw new OptimisticLockingFailureException("Simulated concurrent DB version bump");
            }

            @Override
            public List<DisbursementAuditEntry> findAuditTrail(UUID tenantId, UUID id) {
                return List.of();
            }

            @Override
            public List<DisbursementAuditOutboxEvent> findOutboxEvents(UUID tenantId) {
                return List.of();
            }
        };
        DisbursementConcurrencyGuardService raceService =
                new DisbursementConcurrencyGuardService(optimisticConflictStore, FIXED_CLOCK);
        assertThatThrownBy(() -> raceService.executeDisbursementConcurrently(new DisbursementAuditRequest(
                TENANT_A, raceLoan, "idem-db-opt-race",
                new BigDecimal("5000.00"), "AED", "owner", "corr-opt-race", 0L)))
                .isInstanceOf(DisbursementConcurrencyException.class)
                .satisfies(ex -> assertThat(((DisbursementConcurrencyException) ex).reason())
                        .isEqualTo(ConcurrencyConflictReason.STALE_OPTIMISTIC_VERSION));
        assertThat(raceService.verifyConcurrencyAndReconcile(TENANT_A, raceLoan).concurrencySafe()).isFalse();
    }

    private static void insertLease(
            Connection conn,
            UUID tenantId,
            UUID id,
            UUID loanId,
            long fencingToken,
            String correlationId,
            Instant acquiredAt,
            Instant expiresAt,
            long version
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO loan_disbursement_concurrency_leases "
                        + "(tenant_id, id, loan_id, fencing_token, lock_owner_correlation_id, lease_acquired_at, lease_expires_at, version) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setObject(1, tenantId);
            ps.setObject(2, id);
            ps.setObject(3, loanId);
            ps.setLong(4, fencingToken);
            ps.setString(5, correlationId);
            ps.setTimestamp(6, Timestamp.from(acquiredAt));
            ps.setTimestamp(7, Timestamp.from(expiresAt));
            ps.setLong(8, version);
            ps.executeUpdate();
        }
    }

    private static void insertEvent(
            Connection conn,
            UUID tenantId,
            UUID id,
            UUID loanId,
            String idempotencyKey,
            String outcomeCode,
            long fencingToken,
            long expectedVersion,
            long observedVersion,
            String actorRole,
            String correlationId,
            Instant recordedAt
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO loan_disbursement_concurrency_events "
                        + "(tenant_id, id, loan_id, idempotency_key, outcome_code, fencing_token, expected_version, observed_version, actor_role, correlation_id, recorded_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setObject(1, tenantId);
            ps.setObject(2, id);
            ps.setObject(3, loanId);
            ps.setString(4, idempotencyKey);
            ps.setString(5, outcomeCode);
            ps.setLong(6, fencingToken);
            ps.setLong(7, expectedVersion);
            ps.setLong(8, observedVersion);
            ps.setString(9, actorRole);
            ps.setString(10, correlationId);
            ps.setTimestamp(11, Timestamp.from(recordedAt));
            ps.executeUpdate();
        }
    }

    private static int countRows(Connection conn, String tableName) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + tableName)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static Path resolveMigrationPath() {
        for (Path candidate : List.of(
                Path.of("src/main/resources/db/migration/V188__lend_disbursement_concurrency_guard_rls.sql"),
                Path.of("lending-runtime/src/main/resources/db/migration/V188__lend_disbursement_concurrency_guard_rls.sql")
        )) {
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IllegalStateException("Migration V188__lend_disbursement_concurrency_guard_rls.sql not found");
    }
}
