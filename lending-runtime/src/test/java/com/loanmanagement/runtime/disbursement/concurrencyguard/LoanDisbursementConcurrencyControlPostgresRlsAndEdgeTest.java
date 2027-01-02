package com.loanmanagement.runtime.disbursement.concurrencyguard;

import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditConflictException;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditEntry;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditLedgerState;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditOutboxEvent;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditReceipt;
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
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real PostgreSQL 17 FORCE RLS + fencing lease + CHECK constraints + transactional outbox
 * + append-only journal trigger verification for V203__lend_disbursement_concurrency_control_rls.sql
 * plus edge-guard branch coverage.
 */
class LoanDisbursementConcurrencyControlPostgresRlsAndEdgeTest {

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Instant FIXED_NOW = Instant.parse("2027-01-02T14:40:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_NOW, ZoneOffset.UTC);

    @Test
    void postgres17EnforcesForceRlsFencingLeaseChecksOutboxAndAppendOnlyJournal() throws Exception {
        String migrationSql = Files.readString(resolveMigrationPath());
        UUID loanId = UUID.randomUUID();
        UUID leaseId = UUID.randomUUID();
        UUID journalId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();
        UUID disbursementId = UUID.randomUUID();

        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))) {
            postgres.start();

            try (Connection conn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                try (Statement st = conn.createStatement()) {
                    st.execute(migrationSql);
                    st.execute("CREATE ROLE elms203_rls_app NOLOGIN NOSUPERUSER NOBYPASSRLS");
                    st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON "
                            + "loan_disbursement_fencing_leases, "
                            + "loan_disbursement_concurrency_journal, "
                            + "loan_disbursement_concurrency_outbox "
                            + "TO elms203_rls_app");
                }

                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms203_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_A + "', true)");
                }

                // 1. Valid lease, append-only journal entry, and transactional outbox event insert cleanly
                insertLease(conn, TENANT_A, leaseId, loanId, 1L, "corr-pg-203-001",
                        "ACTIVE", FIXED_NOW, FIXED_NOW.plusSeconds(30), 0L);
                insertJournal(conn, TENANT_A, journalId, loanId, "idem-pg-203-001",
                        "EXECUTED_PRIMARY", 1L, 0L, 1L, new BigDecimal("50000.00"),
                        "AED", "owner", "corr-pg-203-001", FIXED_NOW);
                insertOutbox(conn, TENANT_A, outboxId, loanId, disbursementId, "idem-pg-203-001",
                        1L, "EXECUTED_PRIMARY", new BigDecimal("50000.00"), "AED",
                        DisbursementConcurrencyOutboxEvent.EVENT_TYPE, "PENDING", FIXED_NOW);

                // 2. Duplicate (tenant_id, loan_id) lease rejected by UNIQUE constraint
                var spDupLease = conn.setSavepoint("dup_lease");
                assertThatThrownBy(() -> insertLease(conn, TENANT_A, UUID.randomUUID(), loanId, 2L,
                        "corr-pg-203-dup", "ACTIVE", FIXED_NOW, FIXED_NOW.plusSeconds(30), 0L))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spDupLease);

                // 3. Invalid lease_state rejected by CHECK constraint
                var spBadState = conn.setSavepoint("bad_state");
                assertThatThrownBy(() -> insertLease(conn, TENANT_A, UUID.randomUUID(), UUID.randomUUID(), 1L,
                        "corr-pg-203-bad-state", "ZOMBIE", FIXED_NOW, FIXED_NOW.plusSeconds(30), 0L))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadState);

                // 4. Invalid lease window (expires <= acquired) rejected by CHECK constraint
                var spBadWin = conn.setSavepoint("bad_win");
                assertThatThrownBy(() -> insertLease(conn, TENANT_A, UUID.randomUUID(), UUID.randomUUID(), 1L,
                        "corr-pg-203-bad-win", "ACTIVE", FIXED_NOW, FIXED_NOW, 0L))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadWin);

                // 5. Invalid journal outcome_code rejected by CHECK constraint
                var spBadOutcome = conn.setSavepoint("bad_outcome");
                assertThatThrownBy(() -> insertJournal(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-203-bad", "UNKNOWN_CODE", 1L, 0L, 1L, new BigDecimal("50000.00"),
                        "AED", "owner", "corr-bad", FIXED_NOW))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadOutcome);

                // 6. Duplicate (tenant_id, idempotency_key, fencing_token) outbox rejected by UNIQUE
                var spDupOutbox = conn.setSavepoint("dup_outbox");
                assertThatThrownBy(() -> insertOutbox(conn, TENANT_A, UUID.randomUUID(), loanId, disbursementId,
                        "idem-pg-203-001", 1L, "EXECUTED_PRIMARY", new BigDecimal("50000.00"), "AED",
                        DisbursementConcurrencyOutboxEvent.EVENT_TYPE, "PENDING", FIXED_NOW))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spDupOutbox);

                // 7. Append-only trigger rejects UPDATE and DELETE on concurrency journal
                var spUpd = conn.setSavepoint("upd_journal");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE loan_disbursement_concurrency_journal SET outcome_code = 'REPLAYED_IDEMPOTENT' WHERE id = ?")) {
                        ps.setObject(1, journalId);
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spUpd);

                var spDel = conn.setSavepoint("del_journal");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "DELETE FROM loan_disbursement_concurrency_journal WHERE id = ?")) {
                        ps.setObject(1, journalId);
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spDel);

                conn.commit();

                // 8. Fail-closed when app.current_tenant is unset (0 rows across all 3 tables)
                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms203_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '', true)");
                }
                assertThat(countRows(conn, "loan_disbursement_fencing_leases")).isZero();
                assertThat(countRows(conn, "loan_disbursement_concurrency_journal")).isZero();
                assertThat(countRows(conn, "loan_disbursement_concurrency_outbox")).isZero();
                conn.rollback();

                // 9. Tenant B sees 0 Tenant A rows and cannot insert Tenant A rows (WITH CHECK violation)
                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms203_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_B + "', true)");
                }
                assertThat(countRows(conn, "loan_disbursement_fencing_leases")).isZero();
                assertThat(countRows(conn, "loan_disbursement_concurrency_journal")).isZero();
                assertThat(countRows(conn, "loan_disbursement_concurrency_outbox")).isZero();

                var spCrossInsert = conn.setSavepoint("cross_insert");
                assertThatThrownBy(() -> insertLease(conn, TENANT_A, UUID.randomUUID(), UUID.randomUUID(), 1L,
                        "corr-cross", "ACTIVE", FIXED_NOW, FIXED_NOW.plusSeconds(30), 0L))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spCrossInsert);
                conn.rollback();

                // 10. Tenant A sees its own rows cleanly
                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms203_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_A + "', true)");
                }
                assertThat(countRows(conn, "loan_disbursement_fencing_leases")).isEqualTo(1);
                assertThat(countRows(conn, "loan_disbursement_concurrency_journal")).isEqualTo(1);
                assertThat(countRows(conn, "loan_disbursement_concurrency_outbox")).isEqualTo(1);
                conn.rollback();
            }
        }
    }

    @Test
    void coversEdgeGuardsValidationOptimisticFailureActiveLeaseAndExplicitFencingCommit() throws Exception {
        // Policy validation guards
        assertThatThrownBy(() -> new DisbursementConcurrencyControlPolicy(0, 100L, 30L, 64, 64, Set.of("owner")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyControlPolicy(1, 0L, 30L, 64, 64, Set.of("owner")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyControlPolicy(1, 100L, 0L, 64, 64, Set.of("owner")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyControlPolicy(1, 100L, 30L, 8, 64, Set.of("owner")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyControlPolicy(1, 100L, 30L, 64, 8, Set.of("owner")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyControlPolicy(1, 100L, 30L, 64, 64, Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(DisbursementConcurrencyControlPolicy.defaultPolicy().isRoleAllowed(null)).isFalse();

        // Lease, journal, outbox, receipt invariant guards
        UUID loanId = UUID.randomUUID();
        assertThatThrownBy(() -> new DisbursementLeaseRecord(
                UUID.randomUUID(), TENANT_A, loanId, 0L, "corr", FIXED_NOW, FIXED_NOW.plusSeconds(10),
                DisbursementLeaseState.ACTIVE, 0L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementLeaseRecord(
                UUID.randomUUID(), TENANT_A, loanId, 1L, " ", FIXED_NOW, FIXED_NOW.plusSeconds(10),
                DisbursementLeaseState.ACTIVE, 0L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementLeaseRecord(
                UUID.randomUUID(), TENANT_A, loanId, 1L, "corr", FIXED_NOW, FIXED_NOW,
                DisbursementLeaseState.ACTIVE, 0L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementLeaseRecord(
                UUID.randomUUID(), TENANT_A, loanId, 1L, "corr", FIXED_NOW, FIXED_NOW.plusSeconds(10),
                DisbursementLeaseState.ACTIVE, -1L)).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new DisbursementConcurrencyJournalEntry(
                UUID.randomUUID(), TENANT_A, loanId, " ", "EXECUTED_PRIMARY", 1L, 0L, 1L,
                new BigDecimal("10.00"), "AED", "owner", "corr", FIXED_NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyJournalEntry(
                UUID.randomUUID(), TENANT_A, loanId, "idem", " ", 1L, 0L, 1L,
                new BigDecimal("10.00"), "AED", "owner", "corr", FIXED_NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyJournalEntry(
                UUID.randomUUID(), TENANT_A, loanId, "idem", "EXECUTED_PRIMARY", -1L, 0L, 1L,
                new BigDecimal("10.00"), "AED", "owner", "corr", FIXED_NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyJournalEntry(
                UUID.randomUUID(), TENANT_A, loanId, "idem", "EXECUTED_PRIMARY", 1L, -1L, 1L,
                new BigDecimal("10.00"), "AED", "owner", "corr", FIXED_NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyJournalEntry(
                UUID.randomUUID(), TENANT_A, loanId, "idem", "EXECUTED_PRIMARY", 1L, 0L, 1L,
                BigDecimal.ZERO, "AED", "owner", "corr", FIXED_NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyJournalEntry(
                UUID.randomUUID(), TENANT_A, loanId, "idem", "EXECUTED_PRIMARY", 1L, 0L, 1L,
                new BigDecimal("10.00"), "AE", "owner", "corr", FIXED_NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyJournalEntry(
                UUID.randomUUID(), TENANT_A, loanId, "idem", "EXECUTED_PRIMARY", 1L, 0L, 1L,
                new BigDecimal("10.00"), "AED", " ", "corr", FIXED_NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyJournalEntry(
                UUID.randomUUID(), TENANT_A, loanId, "idem", "EXECUTED_PRIMARY", 1L, 0L, 1L,
                new BigDecimal("10.00"), "AED", "owner", " ", FIXED_NOW)).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new DisbursementConcurrencyOutboxEvent(
                UUID.randomUUID(), TENANT_A, loanId, UUID.randomUUID(), " ", 1L, "EXECUTED_PRIMARY",
                new BigDecimal("10.00"), "AED", DisbursementConcurrencyOutboxEvent.EVENT_TYPE, FIXED_NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyOutboxEvent(
                UUID.randomUUID(), TENANT_A, loanId, UUID.randomUUID(), "idem", 0L, "EXECUTED_PRIMARY",
                new BigDecimal("10.00"), "AED", DisbursementConcurrencyOutboxEvent.EVENT_TYPE, FIXED_NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyOutboxEvent(
                UUID.randomUUID(), TENANT_A, loanId, UUID.randomUUID(), "idem", 1L, " ",
                new BigDecimal("10.00"), "AED", DisbursementConcurrencyOutboxEvent.EVENT_TYPE, FIXED_NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyOutboxEvent(
                UUID.randomUUID(), TENANT_A, loanId, UUID.randomUUID(), "idem", 1L, "EXECUTED_PRIMARY",
                BigDecimal.ZERO, "AED", DisbursementConcurrencyOutboxEvent.EVENT_TYPE, FIXED_NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyOutboxEvent(
                UUID.randomUUID(), TENANT_A, loanId, UUID.randomUUID(), "idem", 1L, "EXECUTED_PRIMARY",
                new BigDecimal("10.00"), "AE", DisbursementConcurrencyOutboxEvent.EVENT_TYPE, FIXED_NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementConcurrencyOutboxEvent(
                UUID.randomUUID(), TENANT_A, loanId, UUID.randomUUID(), "idem", 1L, "EXECUTED_PRIMARY",
                new BigDecimal("10.00"), "AED", " ", FIXED_NOW))
                .isInstanceOf(IllegalArgumentException.class);

        // Service edge guards: default constructor, missing loan, length bounds, currency/principal mismatch
        InMemoryDisbursementAuditStore auditStore = new InMemoryDisbursementAuditStore();
        InMemoryDisbursementConcurrencyControlStore controlStore = new InMemoryDisbursementConcurrencyControlStore();
        DisbursementConcurrencyControlPolicy policy = new DisbursementConcurrencyControlPolicy(
                4, 500L, 30L, 32, 32, Set.of("owner")
        );
        DisbursementConcurrencyControlService defaultService =
                new DisbursementConcurrencyControlService(auditStore, controlStore, FIXED_CLOCK);
        assertThat(defaultService.findJournalEntries(TENANT_A, loanId)).isEmpty();
        assertThat(defaultService.findOutboxEvents(TENANT_A)).isEmpty();

        DisbursementConcurrencyControlService service =
                new DisbursementConcurrencyControlService(auditStore, controlStore, policy, FIXED_CLOCK);

        assertThatThrownBy(() -> service.executeDisbursement(new DisbursementAuditRequest(
                TENANT_A, loanId, "x".repeat(33), new BigDecimal("1000.00"), "AED", "owner", "corr-1", 0L)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("idempotencyKey");
        assertThatThrownBy(() -> service.executeDisbursement(new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-valid-1", new BigDecimal("1000.00"), "AED", "owner", "c".repeat(33), 0L)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("correlationId");
        assertThatThrownBy(() -> service.executeDisbursement(new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-missing-loan", new BigDecimal("1000.00"), "AED", "owner", "corr-missing", 0L)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Loan not found");

        auditStore.seedLoan(new DisbursementAuditLedgerState(
                TENANT_A, loanId, new BigDecimal("15000.00"), "AED", false, 0L, 0L, DisbursementAuditEntry.GENESIS_HASH
        ));

        // Currency mismatch and principal mismatch fail closed
        assertThatThrownBy(() -> service.executeDisbursement(new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-bad-ccy", new BigDecimal("15000.00"), "USD", "owner", "corr-ccy", 0L)))
                .isInstanceOf(DisbursementConcurrencyControlException.class)
                .satisfies(ex -> {
                    DisbursementConcurrencyControlException cce = (DisbursementConcurrencyControlException) ex;
                    assertThat(cce.reason()).isEqualTo(DisbursementConcurrencyViolationReason.CURRENCY_MISMATCH);
                    assertThat(cce.tenantId()).isEqualTo(TENANT_A);
                    assertThat(cce.loanId()).isEqualTo(loanId);
                    assertThat(cce.observedVersion()).isZero();
                });

        assertThatThrownBy(() -> service.executeDisbursement(new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-bad-amt", new BigDecimal("14000.00"), "AED", "owner", "corr-amt", 0L)))
                .isInstanceOf(DisbursementConcurrencyControlException.class)
                .satisfies(ex -> assertThat(((DisbursementConcurrencyControlException) ex).reason())
                        .isEqualTo(DisbursementConcurrencyViolationReason.PRINCIPAL_AMOUNT_MISMATCH));

        // Active unexpired lease blocks competing execution and allows valid commitWithExplicitFencingToken
        controlStore.seedActiveLease(new DisbursementLeaseRecord(
                UUID.randomUUID(), TENANT_A, loanId, 5L, "corr-active-holder",
                FIXED_NOW, FIXED_NOW.plusSeconds(30), DisbursementLeaseState.ACTIVE, 1L
        ));
        assertThatThrownBy(() -> service.executeDisbursement(new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-blocked-by-lease", new BigDecimal("15000.00"), "AED", "owner", "corr-blocked", 0L)))
                .isInstanceOf(DisbursementConcurrencyControlException.class)
                .satisfies(ex -> assertThat(((DisbursementConcurrencyControlException) ex).reason())
                        .isEqualTo(DisbursementConcurrencyViolationReason.LEASE_ACQUISITION_TIMEOUT));

        DisbursementConcurrencyControlReceipt explicitReceipt = service.commitWithExplicitFencingToken(
                new DisbursementAuditRequest(
                        TENANT_A, loanId, "idem-explicit-token", new BigDecimal("15000.00"), "AED", "owner", "corr-active-holder", 0L),
                5L
        );
        assertThat(explicitReceipt.outcome()).isEqualTo(DisbursementConcurrencyControlOutcome.EXECUTED_PRIMARY);
        assertThat(explicitReceipt.fencingToken()).isEqualTo(5L);
        assertThat(explicitReceipt.replayed()).isFalse();

        // Receipt invariant check
        assertThatThrownBy(() -> new DisbursementConcurrencyControlReceipt(
                explicitReceipt.auditReceipt(), DisbursementConcurrencyControlOutcome.EXECUTED_PRIMARY, 0L, false,
                explicitReceipt.concurrencyOutboxEvent()))
                .isInstanceOf(IllegalArgumentException.class);

        // Replay takeover over expired active lease
        controlStore.seedActiveLease(new DisbursementLeaseRecord(
                UUID.randomUUID(), TENANT_A, loanId, 6L, "corr-expired-replay",
                FIXED_NOW.minusSeconds(60), FIXED_NOW.minusSeconds(10), DisbursementLeaseState.ACTIVE, 2L
        ));
        DisbursementConcurrencyControlReceipt replayTakeover = service.executeDisbursement(new DisbursementAuditRequest(
                TENANT_A, loanId, "idem-explicit-token", new BigDecimal("15000.00"), "AED", "owner", "corr-replay-tk", 0L));
        assertThat(replayTakeover.replayed()).isTrue();
        assertThat(replayTakeover.leaseTakenOver()).isTrue();
        assertThat(replayTakeover.fencingToken()).isEqualTo(7L);

        // Defense-in-depth: underlying DisbursementAuditConflictException during replay maps to IDEMPOTENCY_PAYLOAD_CONFLICT
        UUID replayConflictLoanId = UUID.randomUUID();
        InMemoryDisbursementAuditStore conflictBase = new InMemoryDisbursementAuditStore();
        conflictBase.seedLoan(new DisbursementAuditLedgerState(
                TENANT_A, replayConflictLoanId, new BigDecimal("11000.00"), "AED", false, 0L, 0L, DisbursementAuditEntry.GENESIS_HASH
        ));
        DisbursementConcurrencyControlService seedSvc = new DisbursementConcurrencyControlService(
                conflictBase, new InMemoryDisbursementConcurrencyControlStore(), FIXED_CLOCK
        );
        DisbursementAuditReceipt seededReceipt = seedSvc.executeDisbursement(new DisbursementAuditRequest(
                TENANT_A, replayConflictLoanId, "idem-fingerprint-drift", new BigDecimal("11000.00"), "AED", "owner", "corr-seed", 0L
        )).auditReceipt();
        DisbursementAuditStore driftedFingerprintStore = new DisbursementAuditStore() {
            @Override
            public Optional<DisbursementAuditLedgerState> findLoan(UUID tenantId, UUID id) {
                return conflictBase.findLoan(tenantId, id);
            }

            @Override
            public boolean existsLoanInAnyTenant(UUID id) {
                return conflictBase.existsLoanInAnyTenant(id);
            }

            @Override
            public Optional<StoredAuditIdempotency> findIdempotency(UUID tenantId, String key) {
                if ("idem-fingerprint-drift".equals(key)) {
                    return Optional.of(new StoredAuditIdempotency(key, "drifted-sha256", seededReceipt));
                }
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
                throw new DisbursementAuditConflictException("Simulated conflict");
            }

            @Override
            public List<DisbursementAuditEntry> findAuditTrail(UUID tenantId, UUID id) {
                return conflictBase.findAuditTrail(tenantId, id);
            }

            @Override
            public List<DisbursementAuditOutboxEvent> findOutboxEvents(UUID tenantId) {
                return conflictBase.findOutboxEvents(tenantId);
            }
        };
        DisbursementConcurrencyControlService conflictSvc = new DisbursementConcurrencyControlService(
                driftedFingerprintStore, new InMemoryDisbursementConcurrencyControlStore(), FIXED_CLOCK
        );
        assertThatThrownBy(() -> conflictSvc.executeDisbursement(new DisbursementAuditRequest(
                TENANT_A, replayConflictLoanId, "idem-fingerprint-drift", new BigDecimal("11000.00"), "AED", "owner", "corr-drift", 0L)))
                .isInstanceOf(DisbursementConcurrencyControlException.class)
                .satisfies(ex -> assertThat(((DisbursementConcurrencyControlException) ex).reason())
                        .isEqualTo(DisbursementConcurrencyViolationReason.IDEMPOTENCY_PAYLOAD_CONFLICT));

        // OptimisticLockingFailureException from underlying store mapped cleanly to STALE_OPTIMISTIC_VERSION
        UUID optLoanId = UUID.randomUUID();
        InMemoryDisbursementAuditStore baseAudit = new InMemoryDisbursementAuditStore();
        baseAudit.seedLoan(new DisbursementAuditLedgerState(
                TENANT_A, optLoanId, new BigDecimal("9000.00"), "AED", false, 0L, 0L, DisbursementAuditEntry.GENESIS_HASH
        ));
        DisbursementAuditStore throwingAuditStore = new DisbursementAuditStore() {
            @Override
            public Optional<DisbursementAuditLedgerState> findLoan(UUID tenantId, UUID id) {
                return baseAudit.findLoan(tenantId, id);
            }

            @Override
            public boolean existsLoanInAnyTenant(UUID id) {
                return baseAudit.existsLoanInAnyTenant(id);
            }

            @Override
            public Optional<StoredAuditIdempotency> findIdempotency(UUID tenantId, String key) {
                return baseAudit.findIdempotency(tenantId, key);
            }

            @Override
            public DisbursementAuditLedgerState commitAuditedTransitionAtomically(
                    DisbursementAuditLedgerState updatedState,
                    long expectedVersion,
                    StoredAuditIdempotency idempotencyToStoreOrNull,
                    DisbursementAuditEntry auditEntry,
                    DisbursementAuditOutboxEvent outboxEvent
            ) {
                throw new OptimisticLockingFailureException("Simulated concurrent DB commit");
            }

            @Override
            public List<DisbursementAuditEntry> findAuditTrail(UUID tenantId, UUID id) {
                return baseAudit.findAuditTrail(tenantId, id);
            }

            @Override
            public List<DisbursementAuditOutboxEvent> findOutboxEvents(UUID tenantId) {
                return baseAudit.findOutboxEvents(tenantId);
            }
        };
        DisbursementConcurrencyControlService optService = new DisbursementConcurrencyControlService(
                throwingAuditStore, new InMemoryDisbursementConcurrencyControlStore(), FIXED_CLOCK
        );
        assertThatThrownBy(() -> optService.executeDisbursement(new DisbursementAuditRequest(
                TENANT_A, optLoanId, "idem-opt-fail", new BigDecimal("9000.00"), "AED", "owner", "corr-opt", 0L)))
                .isInstanceOf(DisbursementConcurrencyControlException.class)
                .satisfies(ex -> assertThat(((DisbursementConcurrencyControlException) ex).reason())
                        .isEqualTo(DisbursementConcurrencyViolationReason.STALE_OPTIMISTIC_VERSION));

        // Interrupted waiter on loan lock maps cleanly to LEASE_ACQUISITION_TIMEOUT
        UUID intLoanId = UUID.randomUUID();
        auditStore.seedLoan(new DisbursementAuditLedgerState(
                TENANT_A, intLoanId, new BigDecimal("7000.00"), "AED", false, 0L, 0L, DisbursementAuditEntry.GENESIS_HASH
        ));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<DisbursementConcurrencyControlReceipt> holder = pool.submit(() ->
                    service.executeDisbursementWithHook(
                            new DisbursementAuditRequest(
                                    TENANT_A, intLoanId, "idem-int-holder", new BigDecimal("7000.00"),
                                    "AED", "owner", "corr-int-holder", 0L),
                            () -> {
                                entered.countDown();
                                try {
                                    release.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException ie) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                    )
            );
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            Thread waiter = new Thread(() -> assertThatThrownBy(() -> service.executeDisbursement(
                    new DisbursementAuditRequest(
                            TENANT_A, intLoanId, "idem-int-waiter", new BigDecimal("7000.00"),
                            "AED", "owner", "corr-int-waiter", 0L)))
                    .isInstanceOf(DisbursementConcurrencyControlException.class)
                    .satisfies(ex -> assertThat(((DisbursementConcurrencyControlException) ex).reason())
                            .isEqualTo(DisbursementConcurrencyViolationReason.LEASE_ACQUISITION_TIMEOUT)));
            waiter.start();
            waiter.interrupt();
            waiter.join(5_000L);
            assertThat(waiter.isAlive()).isFalse();

            release.countDown();
            assertThat(holder.get(5, TimeUnit.SECONDS).outcome())
                    .isEqualTo(DisbursementConcurrencyControlOutcome.EXECUTED_PRIMARY);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private static Path resolveMigrationPath() {
        for (Path root : List.of(Path.of("."), Path.of(".."), Path.of("../.."))) {
            Path candidate = root.resolve(
                    "lending-runtime/src/main/resources/db/migration/V203__lend_disbursement_concurrency_control_rls.sql"
            ).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
            Path direct = root.resolve(
                    "src/main/resources/db/migration/V203__lend_disbursement_concurrency_control_rls.sql"
            ).normalize();
            if (Files.exists(direct)) {
                return direct;
            }
        }
        throw new IllegalStateException("Could not locate V203__lend_disbursement_concurrency_control_rls.sql");
    }

    private static void insertLease(
            Connection conn,
            UUID tenantId,
            UUID id,
            UUID loanId,
            long fencingToken,
            String ownerCorrelationId,
            String leaseState,
            Instant acquiredAt,
            Instant expiresAt,
            long version
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO loan_disbursement_fencing_leases "
                        + "(tenant_id, id, loan_id, fencing_token, owner_correlation_id, lease_state, lease_acquired_at, lease_expires_at, version) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setObject(1, tenantId);
            ps.setObject(2, id);
            ps.setObject(3, loanId);
            ps.setLong(4, fencingToken);
            ps.setString(5, ownerCorrelationId);
            ps.setString(6, leaseState);
            ps.setTimestamp(7, Timestamp.from(acquiredAt));
            ps.setTimestamp(8, Timestamp.from(expiresAt));
            ps.setLong(9, version);
            ps.executeUpdate();
        }
    }

    private static void insertJournal(
            Connection conn,
            UUID tenantId,
            UUID id,
            UUID loanId,
            String idempotencyKey,
            String outcomeCode,
            long fencingToken,
            long expectedVersion,
            long observedVersion,
            BigDecimal principalAmount,
            String currency,
            String actorRole,
            String correlationId,
            Instant recordedAt
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO loan_disbursement_concurrency_journal "
                        + "(tenant_id, id, loan_id, idempotency_key, outcome_code, fencing_token, expected_version, "
                        + "observed_version, principal_amount, currency, actor_role, correlation_id, recorded_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setObject(1, tenantId);
            ps.setObject(2, id);
            ps.setObject(3, loanId);
            ps.setString(4, idempotencyKey);
            ps.setString(5, outcomeCode);
            ps.setLong(6, fencingToken);
            ps.setLong(7, expectedVersion);
            ps.setLong(8, observedVersion);
            ps.setBigDecimal(9, principalAmount);
            ps.setString(10, currency);
            ps.setString(11, actorRole);
            ps.setString(12, correlationId);
            ps.setTimestamp(13, Timestamp.from(recordedAt));
            ps.executeUpdate();
        }
    }

    private static void insertOutbox(
            Connection conn,
            UUID tenantId,
            UUID id,
            UUID loanId,
            UUID disbursementId,
            String idempotencyKey,
            long fencingToken,
            String outcomeCode,
            BigDecimal principalAmount,
            String currency,
            String eventType,
            String status,
            Instant createdAt
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO loan_disbursement_concurrency_outbox "
                        + "(tenant_id, id, loan_id, disbursement_id, idempotency_key, fencing_token, outcome_code, "
                        + "principal_amount, currency, event_type, status, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setObject(1, tenantId);
            ps.setObject(2, id);
            ps.setObject(3, loanId);
            ps.setObject(4, disbursementId);
            ps.setString(5, idempotencyKey);
            ps.setLong(6, fencingToken);
            ps.setString(7, outcomeCode);
            ps.setBigDecimal(8, principalAmount);
            ps.setString(9, currency);
            ps.setString(10, eventType);
            ps.setString(11, status);
            ps.setTimestamp(12, Timestamp.from(createdAt));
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
}
