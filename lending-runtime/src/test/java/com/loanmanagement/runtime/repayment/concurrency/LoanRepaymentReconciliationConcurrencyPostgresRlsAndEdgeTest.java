package com.loanmanagement.runtime.repayment.concurrency;

import com.loanmanagement.runtime.repayment.audit.InMemoryRepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditConflictException;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditEntry;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditOutboxEvent;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentBalanceDriftException;
import com.loanmanagement.runtime.repayment.audit.RepaymentLedgerStatus;
import com.loanmanagement.runtime.repayment.audit.RepaymentScheduleInstallment;
import com.loanmanagement.runtime.repayment.audit.StoredRepaymentAuditIdempotency;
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
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real PostgreSQL 17 FORCE RLS + unique lease + monetary conservation CHECK constraints + append-only
 * trigger verification for V204__lend_repayment_reconciliation_concurrency_guard_rls.sql, plus edge-guard
 * branch coverage for ELMS-204.
 */
class LoanRepaymentReconciliationConcurrencyPostgresRlsAndEdgeTest {

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2027-01-02T12:00:00Z"), ZoneOffset.UTC);

    @Test
    void postgres17EnforcesForceRlsUniqueLeaseConservationChecksAndAppendOnlyConcurrencyEvents() throws Exception {
        String migrationSql = Files.readString(resolveMigrationPath());
        UUID loanId = UUID.randomUUID();
        UUID leaseId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();
        UUID repaymentId = UUID.randomUUID();
        Instant now = Instant.parse("2027-01-02T12:00:00Z");

        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))) {
            postgres.start();

            try (Connection conn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                try (Statement st = conn.createStatement()) {
                    st.execute(migrationSql);
                    st.execute("CREATE ROLE elms204_rls_app NOLOGIN NOSUPERUSER NOBYPASSRLS");
                    st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON "
                            + "loan_repayment_concurrency_leases, "
                            + "loan_repayment_concurrency_events, "
                            + "loan_repayment_concurrency_outbox "
                            + "TO elms204_rls_app");
                }

                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms204_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_A + "', true)");
                }

                // 1. Valid lease, append-only event, and outbox rows insert cleanly
                insertLease(conn, TENANT_A, leaseId, loanId, 1L, "corr-pg-204-001", now, now.plusSeconds(30), 0L);
                insertEvent(conn, TENANT_A, eventId, loanId, "idem-pg-204-001", "EXECUTED_PRIMARY",
                        1L, 0L, 1L, new BigDecimal("4300.00"), new BigDecimal("4000.00"),
                        new BigDecimal("300.00"), new BigDecimal("8000.00"), new BigDecimal("300.00"),
                        "owner", "corr-pg-204-001", now);
                insertOutbox(conn, TENANT_A, outboxId, loanId, repaymentId, "idem-pg-204-001",
                        RepaymentConcurrencyOutboxEvent.EVENT_TYPE, "EXECUTED_PRIMARY", 1L, 1L,
                        new BigDecimal("4000.00"), new BigDecimal("300.00"),
                        new BigDecimal("8000.00"), new BigDecimal("300.00"), "corr-pg-204-001", now);

                // 2. Duplicate (tenant_id, loan_id) lease rejected by UNIQUE constraint
                var spDupLease = conn.setSavepoint("dup_lease");
                assertThatThrownBy(() -> insertLease(conn, TENANT_A, UUID.randomUUID(), loanId,
                        2L, "corr-pg-204-002", now, now.plusSeconds(30), 1L))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spDupLease);

                // 3. Invalid lease window (expires <= acquired) rejected by CHECK constraint
                var spBadLease = conn.setSavepoint("bad_lease");
                assertThatThrownBy(() -> insertLease(conn, TENANT_A, UUID.randomUUID(), UUID.randomUUID(),
                        1L, "corr-pg-204-bad-win", now, now, 0L))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadLease);

                // 4. Invalid outcome_code rejected by CHECK constraint
                var spBadOutcome = conn.setSavepoint("bad_outcome");
                assertThatThrownBy(() -> insertEvent(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-204-bad", "UNKNOWN_OUTCOME", 0L, 0L, 0L,
                        new BigDecimal("100.00"), BigDecimal.ZERO, BigDecimal.ZERO,
                        new BigDecimal("8000.00"), new BigDecimal("300.00"),
                        "owner", "corr-pg-bad", now))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadOutcome);

                // 5. Allocation conservation CHECK rejects principal + interest > payment_amount
                var spBadConservation = conn.setSavepoint("bad_conservation");
                assertThatThrownBy(() -> insertEvent(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-204-alloc", "EXECUTED_PRIMARY", 2L, 1L, 2L,
                        new BigDecimal("100.00"), new BigDecimal("80.00"), new BigDecimal("30.00"),
                        new BigDecimal("7920.00"), new BigDecimal("270.00"),
                        "owner", "corr-pg-alloc", now))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadConservation);

                // 6. Negative remaining principal CHECK rejects negative balance drift
                var spNegBalance = conn.setSavepoint("neg_balance");
                assertThatThrownBy(() -> insertEvent(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-204-neg", "EXECUTED_PRIMARY", 2L, 1L, 2L,
                        new BigDecimal("100.00"), new BigDecimal("100.00"), BigDecimal.ZERO,
                        new BigDecimal("-0.01"), new BigDecimal("300.00"),
                        "owner", "corr-pg-neg", now))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spNegBalance);

                // 7. Append-only trigger rejects UPDATE and DELETE on concurrency events
                var spUpd = conn.setSavepoint("upd_event");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE loan_repayment_concurrency_events SET outcome_code = 'REPLAYED_IDEMPOTENT' WHERE id = ?")) {
                        ps.setObject(1, eventId);
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spUpd);

                var spDel = conn.setSavepoint("del_event");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "DELETE FROM loan_repayment_concurrency_events WHERE id = ?")) {
                        ps.setObject(1, eventId);
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spDel);

                // 8. Cross-tenant FORCE RLS isolation: Tenant B sees 0 rows and cannot write Tenant A rows
                try (Statement st = conn.createStatement()) {
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_B + "', true)");
                }
                assertThat(countRows(conn, "loan_repayment_concurrency_leases")).isZero();
                assertThat(countRows(conn, "loan_repayment_concurrency_events")).isZero();
                assertThat(countRows(conn, "loan_repayment_concurrency_outbox")).isZero();

                var spCross = conn.setSavepoint("cross_tenant_ins");
                assertThatThrownBy(() -> insertEvent(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-204-cross", "CROSS_TENANT_ACCESS_DENIED", 0L, 0L, -1L,
                        new BigDecimal("100.00"), BigDecimal.ZERO, BigDecimal.ZERO,
                        BigDecimal.ZERO, BigDecimal.ZERO, "owner", "corr-cross", now))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spCross);

                // 9. Missing tenant context fails closed (0 rows visible)
                try (Statement st = conn.createStatement()) {
                    st.execute("SELECT set_config('app.current_tenant', '', true)");
                }
                assertThat(countRows(conn, "loan_repayment_concurrency_leases")).isZero();
                assertThat(countRows(conn, "loan_repayment_concurrency_events")).isZero();
                assertThat(countRows(conn, "loan_repayment_concurrency_outbox")).isZero();

                conn.commit();
            }
        }
    }

    @Test
    void lockTimeoutInterruptedWaitPolicyBoundsDriftChecksAndUnderlyingStoreErrorsAreHandledFailClosed()
            throws Exception {
        // Policy compact constructor bounds
        assertThatThrownBy(() -> new RepaymentConcurrencyPolicy(0, 100L, 30L, 128, 128, Set.of("owner")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyPolicy(1, 0L, 30L, 128, 128, Set.of("owner")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyPolicy(1, 100L, 0L, 128, 128, Set.of("owner")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyPolicy(1, 100L, 30L, 0, 128, Set.of("owner")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyPolicy(1, 100L, 30L, 128, 0, Set.of("owner")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyPolicy(1, 100L, 30L, 128, 128, Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyPolicy(1, 100L, 30L, 128, 128, Set.of("   ")))
                .isInstanceOf(IllegalArgumentException.class);

        // Lease, Event, Outbox, Receipt validation bounds
        Instant now = Instant.now(FIXED_CLOCK);
        UUID loanId = UUID.randomUUID();
        assertThatThrownBy(() -> new RepaymentConcurrencyLease(
                UUID.randomUUID(), TENANT_A, loanId, 0L, "corr", now, now.plusSeconds(10), 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyLease(
                UUID.randomUUID(), TENANT_A, loanId, 1L, " ", now, now.plusSeconds(10), 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyLease(
                UUID.randomUUID(), TENANT_A, loanId, 1L, "corr", now, now, 0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyLease(
                UUID.randomUUID(), TENANT_A, loanId, 1L, "corr", now, now.plusSeconds(10), -1L))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new RepaymentConcurrencyEvent(
                UUID.randomUUID(), TENANT_A, loanId, " ", "EXECUTED_PRIMARY", 1L, 0L, 1L,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                "owner", "corr", now))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyEvent(
                UUID.randomUUID(), TENANT_A, loanId, "idem", " ", 1L, 0L, 1L,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                "owner", "corr", now))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyEvent(
                UUID.randomUUID(), TENANT_A, loanId, "idem", "EXECUTED_PRIMARY", -1L, 0L, 1L,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                "owner", "corr", now))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyEvent(
                UUID.randomUUID(), TENANT_A, loanId, "idem", "EXECUTED_PRIMARY", 1L, -1L, 1L,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                "owner", "corr", now))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyEvent(
                UUID.randomUUID(), TENANT_A, loanId, "idem", "EXECUTED_PRIMARY", 1L, 0L, -2L,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                "owner", "corr", now))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyEvent(
                UUID.randomUUID(), TENANT_A, loanId, "idem", "EXECUTED_PRIMARY", 1L, 0L, 1L,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                " ", "corr", now))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyEvent(
                UUID.randomUUID(), TENANT_A, loanId, "idem", "EXECUTED_PRIMARY", 1L, 0L, 1L,
                BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                "owner", " ", now))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new RepaymentConcurrencyOutboxEvent(
                UUID.randomUUID(), TENANT_A, loanId, UUID.randomUUID(), " ",
                RepaymentConcurrencyOutboxEvent.EVENT_TYPE, "EXECUTED_PRIMARY", 1L, 1L,
                BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "corr", now))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyOutboxEvent(
                UUID.randomUUID(), TENANT_A, loanId, UUID.randomUUID(), "idem",
                " ", "EXECUTED_PRIMARY", 1L, 1L,
                BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "corr", now))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyOutboxEvent(
                UUID.randomUUID(), TENANT_A, loanId, UUID.randomUUID(), "idem",
                RepaymentConcurrencyOutboxEvent.EVENT_TYPE, " ", 1L, 1L,
                BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "corr", now))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyOutboxEvent(
                UUID.randomUUID(), TENANT_A, loanId, UUID.randomUUID(), "idem",
                RepaymentConcurrencyOutboxEvent.EVENT_TYPE, "EXECUTED_PRIMARY", 0L, 1L,
                BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "corr", now))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyOutboxEvent(
                UUID.randomUUID(), TENANT_A, loanId, UUID.randomUUID(), "idem",
                RepaymentConcurrencyOutboxEvent.EVENT_TYPE, "EXECUTED_PRIMARY", 1L, -1L,
                BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "corr", now))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentConcurrencyOutboxEvent(
                UUID.randomUUID(), TENANT_A, loanId, UUID.randomUUID(), "idem",
                RepaymentConcurrencyOutboxEvent.EVENT_TYPE, "EXECUTED_PRIMARY", 1L, 1L,
                BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, " ", now))
                .isInstanceOf(IllegalArgumentException.class);

        // 3-arg constructor, empty store queries, request bounds, actor role, currency mismatch, unknown loan
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentConcurrencyStore concurrencyStore = new InMemoryRepaymentConcurrencyStore();
        RepaymentReconciliationConcurrencyGuardService defaultSvc =
                new RepaymentReconciliationConcurrencyGuardService(auditStore, concurrencyStore, FIXED_CLOCK);

        assertThat(defaultSvc.findConcurrencyEvents(TENANT_A, loanId)).isEmpty();
        assertThat(defaultSvc.findActiveLease(TENANT_A, loanId)).isEmpty();
        assertThat(defaultSvc.findOutboxEvents(TENANT_A)).isEmpty();

        UUID seededLoan = seedStandardLoan(auditStore, TENANT_A);
        RepaymentConcurrencyReport beforeReport = defaultSvc.verifyConcurrencyAndReconcile(TENANT_A, seededLoan);
        assertThat(beforeReport.concurrencySafe()).isFalse();
        assertThat(beforeReport.highestFencingToken()).isZero();

        // Key / correlation overflow
        assertThatThrownBy(() -> defaultSvc.executeRepaymentConcurrently(new RepaymentAuditRequest(
                TENANT_A, seededLoan, "k".repeat(129), new BigDecimal("100.00"), "AED", "owner", "corr", 0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("idempotencyKey");
        assertThatThrownBy(() -> defaultSvc.executeRepaymentConcurrently(new RepaymentAuditRequest(
                TENANT_A, seededLoan, "idem-ok", new BigDecimal("100.00"), "AED", "owner", "c".repeat(129), 0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("correlationId");

        // Disallowed actor role
        assertThatThrownBy(() -> defaultSvc.executeRepaymentConcurrently(new RepaymentAuditRequest(
                TENANT_A, seededLoan, "idem-role", new BigDecimal("100.00"), "AED", "untrusted-bot", "corr-role", 0L)))
                .isInstanceOf(RepaymentConcurrencyException.class)
                .satisfies(ex -> {
                    RepaymentConcurrencyException rce = (RepaymentConcurrencyException) ex;
                    assertThat(rce.reason()).isEqualTo(RepaymentConcurrencyConflictReason.DISALLOWED_ACTOR_ROLE);
                    assertThat(rce.tenantId()).isEqualTo(TENANT_A);
                    assertThat(rce.loanId()).isEqualTo(seededLoan);
                    assertThat(rce.idempotencyKey()).isEqualTo("idem-role");
                });

        // Unknown loan
        assertThatThrownBy(() -> defaultSvc.executeRepaymentConcurrently(new RepaymentAuditRequest(
                TENANT_A, UUID.randomUUID(), "idem-unknown", new BigDecimal("100.00"), "AED", "owner", "corr-unk", 0L)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Loan not found");

        // Currency mismatch
        assertThatThrownBy(() -> defaultSvc.executeRepaymentConcurrently(new RepaymentAuditRequest(
                TENANT_A, seededLoan, "idem-ccy", new BigDecimal("100.00"), "USD", "owner", "corr-ccy", 0L)))
                .isInstanceOf(RepaymentConcurrencyException.class)
                .satisfies(ex -> assertThat(((RepaymentConcurrencyException) ex).reason())
                        .isEqualTo(RepaymentConcurrencyConflictReason.CURRENCY_MISMATCH));

        // Pre-repayment drift variants: empty installments, scheduledPrincipal mismatch, principal conservation,
        // scheduledInterest mismatch, interest conservation
        assertDriftRejected(defaultSvc, auditStore, new RepaymentAuditLedgerState(
                TENANT_A, UUID.randomUUID(), "AED", new BigDecimal("1000.00"), new BigDecimal("1000.00"),
                new BigDecimal("100.00"), BigDecimal.ZERO, BigDecimal.ZERO, RepaymentLedgerStatus.ACTIVE,
                0L, 0L, RepaymentAuditEntry.GENESIS_HASH, List.of()));
        assertDriftRejected(defaultSvc, auditStore, new RepaymentAuditLedgerState(
                TENANT_A, UUID.randomUUID(), "AED", new BigDecimal("1000.00"), new BigDecimal("1000.00"),
                new BigDecimal("100.00"), BigDecimal.ZERO, BigDecimal.ZERO, RepaymentLedgerStatus.ACTIVE,
                0L, 0L, RepaymentAuditEntry.GENESIS_HASH,
                List.of(new RepaymentScheduleInstallment(1, new BigDecimal("900.00"), new BigDecimal("100.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO))));
        assertDriftRejected(defaultSvc, auditStore, new RepaymentAuditLedgerState(
                TENANT_A, UUID.randomUUID(), "AED", new BigDecimal("1000.00"), new BigDecimal("900.00"),
                new BigDecimal("100.00"), BigDecimal.ZERO, BigDecimal.ZERO, RepaymentLedgerStatus.ACTIVE,
                0L, 0L, RepaymentAuditEntry.GENESIS_HASH,
                List.of(new RepaymentScheduleInstallment(1, new BigDecimal("1000.00"), new BigDecimal("100.00"),
                        new BigDecimal("100.00"), BigDecimal.ZERO))));
        assertDriftRejected(defaultSvc, auditStore, new RepaymentAuditLedgerState(
                TENANT_A, UUID.randomUUID(), "AED", new BigDecimal("1000.00"), new BigDecimal("1000.00"),
                new BigDecimal("100.00"), BigDecimal.ZERO, BigDecimal.ZERO, RepaymentLedgerStatus.ACTIVE,
                0L, 0L, RepaymentAuditEntry.GENESIS_HASH,
                List.of(new RepaymentScheduleInstallment(1, new BigDecimal("1000.00"), new BigDecimal("80.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO))));
        assertDriftRejected(defaultSvc, auditStore, new RepaymentAuditLedgerState(
                TENANT_A, UUID.randomUUID(), "AED", new BigDecimal("1000.00"), new BigDecimal("1000.00"),
                new BigDecimal("100.00"), BigDecimal.ZERO, new BigDecimal("10.00"), RepaymentLedgerStatus.ACTIVE,
                0L, 0L, RepaymentAuditEntry.GENESIS_HASH,
                List.of(new RepaymentScheduleInstallment(1, new BigDecimal("1000.00"), new BigDecimal("100.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO))));

        // Lock acquisition timeout & interrupted lock wait
        RepaymentConcurrencyPolicy shortTimeoutPolicy = new RepaymentConcurrencyPolicy(
                4, 25L, 30L, 128, 128, Set.of("owner")
        );
        RepaymentReconciliationConcurrencyGuardService timeoutSvc = new RepaymentReconciliationConcurrencyGuardService(
                auditStore, concurrencyStore, shortTimeoutPolicy, FIXED_CLOCK
        );
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<RepaymentConcurrencyReceipt> holder = pool.submit(() ->
                    timeoutSvc.executeRepaymentConcurrentlyWithHook(
                            new RepaymentAuditRequest(TENANT_A, seededLoan, "idem-lock-hold",
                                    new BigDecimal("4300.00"), "AED", "owner", "corr-hold", 0L),
                            () -> {
                                entered.countDown();
                                try {
                                    release.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                    )
            );
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> timeoutSvc.executeRepaymentConcurrently(
                    new RepaymentAuditRequest(TENANT_A, seededLoan, "idem-lock-timeout",
                            new BigDecimal("4300.00"), "AED", "owner", "corr-timeout", 0L)))
                    .isInstanceOf(RepaymentConcurrencyException.class)
                    .satisfies(ex -> assertThat(((RepaymentConcurrencyException) ex).reason())
                            .isEqualTo(RepaymentConcurrencyConflictReason.LOCK_ACQUISITION_TIMEOUT));

            AtomicBoolean interruptPreserved = new AtomicBoolean(false);
            Future<RepaymentConcurrencyException> interruptedFuture = pool.submit(() -> {
                Thread.currentThread().interrupt();
                try {
                    timeoutSvc.executeRepaymentConcurrently(
                            new RepaymentAuditRequest(TENANT_A, seededLoan, "idem-lock-intr",
                                    new BigDecimal("4300.00"), "AED", "owner", "corr-intr", 0L));
                    return null;
                } catch (RepaymentConcurrencyException ex) {
                    interruptPreserved.set(Thread.currentThread().isInterrupted());
                    Thread.interrupted();
                    return ex;
                }
            });
            RepaymentConcurrencyException intrEx = interruptedFuture.get(5, TimeUnit.SECONDS);
            assertThat(intrEx).isNotNull();
            assertThat(intrEx.reason()).isEqualTo(RepaymentConcurrencyConflictReason.LOCK_ACQUISITION_TIMEOUT);
            assertThat(interruptPreserved.get()).isTrue();

            release.countDown();
            RepaymentConcurrencyReceipt receipt = holder.get(5, TimeUnit.SECONDS);
            assertThat(receipt.replayed()).isFalse();
            assertThatThrownBy(() -> new RepaymentConcurrencyReceipt(
                    receipt.auditReceipt(), RepaymentConcurrencyOutcome.EXECUTED_PRIMARY, 0L, receipt.outboxEvent()))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        // Underlying store exceptions: OptimisticLockingFailureException, RepaymentBalanceDriftException (all mappings),
        // RepaymentAuditConflictException
        assertStoreExceptionMapping(
                new OptimisticLockingFailureException("db version conflict"),
                RepaymentConcurrencyConflictReason.STALE_OPTIMISTIC_VERSION
        );
        assertStoreExceptionMapping(
                new RepaymentBalanceDriftException("OVERPAYMENT_EXCEEDS_PAYOFF", "exceeded"),
                RepaymentConcurrencyConflictReason.OVERPAYMENT_EXCEEDS_PAYOFF
        );
        assertStoreExceptionMapping(
                new RepaymentBalanceDriftException("LOAN_ALREADY_PAID_OFF", "paid off"),
                RepaymentConcurrencyConflictReason.LOAN_ALREADY_PAID_OFF
        );
        assertStoreExceptionMapping(
                new RepaymentBalanceDriftException("NEGATIVE_BALANCE_DRIFT", "negative"),
                RepaymentConcurrencyConflictReason.PRE_REPAYMENT_BALANCE_DRIFT
        );
        assertStoreExceptionMapping(
                new RepaymentAuditConflictException("conflict on commit"),
                RepaymentConcurrencyConflictReason.IDEMPOTENCY_PAYLOAD_CONFLICT
        );
    }

    private static void assertDriftRejected(
            RepaymentReconciliationConcurrencyGuardService service,
            InMemoryRepaymentAuditStore store,
            RepaymentAuditLedgerState driftedLoan
    ) {
        store.seedLoan(driftedLoan);
        assertThatThrownBy(() -> service.executeRepaymentConcurrently(new RepaymentAuditRequest(
                TENANT_A, driftedLoan.loanId(), "idem-drift-" + driftedLoan.loanId(),
                new BigDecimal("100.00"), "AED", "owner", "corr-drift", 0L)))
                .isInstanceOf(RepaymentConcurrencyException.class)
                .satisfies(ex -> assertThat(((RepaymentConcurrencyException) ex).reason())
                        .isEqualTo(RepaymentConcurrencyConflictReason.PRE_REPAYMENT_BALANCE_DRIFT));
    }

    private static void assertStoreExceptionMapping(
            RuntimeException toThrow,
            RepaymentConcurrencyConflictReason expectedReason
    ) {
        InMemoryRepaymentAuditStore delegate = new InMemoryRepaymentAuditStore();
        UUID loanId = seedStandardLoan(delegate, TENANT_A);
        RepaymentAuditStore throwingStore = new RepaymentAuditStore() {
            @Override
            public Optional<RepaymentAuditLedgerState> findLoan(UUID tenantId, UUID id) {
                return delegate.findLoan(tenantId, id);
            }

            @Override
            public boolean existsLoanInAnyTenant(UUID id) {
                return delegate.existsLoanInAnyTenant(id);
            }

            @Override
            public Optional<StoredRepaymentAuditIdempotency> findIdempotency(UUID tenantId, String key) {
                return delegate.findIdempotency(tenantId, key);
            }

            @Override
            public RepaymentAuditLedgerState commitAuditedTransitionAtomically(
                    RepaymentAuditLedgerState updatedState,
                    long expectedVersion,
                    StoredRepaymentAuditIdempotency idempotencyToStoreOrNull,
                    RepaymentAuditEntry auditEntry,
                    RepaymentAuditOutboxEvent outboxEvent
            ) {
                throw toThrow;
            }

            @Override
            public List<RepaymentAuditEntry> findAuditTrail(UUID tenantId, UUID id) {
                return delegate.findAuditTrail(tenantId, id);
            }

            @Override
            public List<RepaymentAuditOutboxEvent> findOutboxEvents(UUID tenantId) {
                return delegate.findOutboxEvents(tenantId);
            }
        };

        InMemoryRepaymentConcurrencyStore concStore = new InMemoryRepaymentConcurrencyStore();
        RepaymentReconciliationConcurrencyGuardService svc =
                new RepaymentReconciliationConcurrencyGuardService(throwingStore, concStore, FIXED_CLOCK);

        assertThatThrownBy(() -> svc.executeRepaymentConcurrently(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-throw-" + expectedReason.name(),
                new BigDecimal("4300.00"), "AED", "owner", "corr-throw", 0L)))
                .isInstanceOf(RepaymentConcurrencyException.class)
                .satisfies(ex -> assertThat(((RepaymentConcurrencyException) ex).reason())
                        .isEqualTo(expectedReason));
    }

    private static UUID seedStandardLoan(InMemoryRepaymentAuditStore store, UUID tenantId) {
        UUID loanId = UUID.randomUUID();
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
        return loanId;
    }

    private static Path resolveMigrationPath() {
        String rel = "lending-runtime/src/main/resources/db/migration/V204__lend_repayment_reconciliation_concurrency_guard_rls.sql";
        for (Path base : List.of(Path.of("."), Path.of(".."), Path.of("../.."))) {
            Path candidate = base.resolve(rel).normalize();
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        Path direct = Path.of("src/main/resources/db/migration/V204__lend_repayment_reconciliation_concurrency_guard_rls.sql");
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        throw new IllegalStateException("Could not locate V204 migration SQL file");
    }

    private static void insertLease(
            Connection conn,
            UUID tenantId,
            UUID leaseId,
            UUID loanId,
            long fencingToken,
            String correlationId,
            Instant acquiredAt,
            Instant expiresAt,
            long version
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO loan_repayment_concurrency_leases "
                        + "(tenant_id, id, loan_id, fencing_token, lock_owner_correlation_id, "
                        + "lease_acquired_at, lease_expires_at, version) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setObject(1, tenantId);
            ps.setObject(2, leaseId);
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
            UUID eventId,
            UUID loanId,
            String idempotencyKey,
            String outcomeCode,
            long fencingToken,
            long expectedVersion,
            long observedVersion,
            BigDecimal paymentAmount,
            BigDecimal principalApplied,
            BigDecimal interestApplied,
            BigDecimal remainingPrincipalAfter,
            BigDecimal remainingInterestAfter,
            String actorRole,
            String correlationId,
            Instant recordedAt
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO loan_repayment_concurrency_events "
                        + "(tenant_id, id, loan_id, idempotency_key, outcome_code, fencing_token, "
                        + "expected_version, observed_version, payment_amount, principal_applied, "
                        + "interest_applied, remaining_principal_after, remaining_interest_after, "
                        + "actor_role, correlation_id, recorded_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setObject(1, tenantId);
            ps.setObject(2, eventId);
            ps.setObject(3, loanId);
            ps.setString(4, idempotencyKey);
            ps.setString(5, outcomeCode);
            ps.setLong(6, fencingToken);
            ps.setLong(7, expectedVersion);
            ps.setLong(8, observedVersion);
            ps.setBigDecimal(9, paymentAmount);
            ps.setBigDecimal(10, principalApplied);
            ps.setBigDecimal(11, interestApplied);
            ps.setBigDecimal(12, remainingPrincipalAfter);
            ps.setBigDecimal(13, remainingInterestAfter);
            ps.setString(14, actorRole);
            ps.setString(15, correlationId);
            ps.setTimestamp(16, Timestamp.from(recordedAt));
            ps.executeUpdate();
        }
    }

    private static void insertOutbox(
            Connection conn,
            UUID tenantId,
            UUID outboxId,
            UUID loanId,
            UUID repaymentId,
            String idempotencyKey,
            String eventType,
            String outcomeCode,
            long fencingToken,
            long ledgerVersion,
            BigDecimal principalApplied,
            BigDecimal interestApplied,
            BigDecimal remainingPrincipalAfter,
            BigDecimal remainingInterestAfter,
            String correlationId,
            Instant occurredAt
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO loan_repayment_concurrency_outbox "
                        + "(tenant_id, id, loan_id, repayment_id, idempotency_key, event_type, outcome_code, "
                        + "fencing_token, ledger_version, principal_applied, interest_applied, "
                        + "remaining_principal_after, remaining_interest_after, correlation_id, occurred_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setObject(1, tenantId);
            ps.setObject(2, outboxId);
            ps.setObject(3, loanId);
            ps.setObject(4, repaymentId);
            ps.setString(5, idempotencyKey);
            ps.setString(6, eventType);
            ps.setString(7, outcomeCode);
            ps.setLong(8, fencingToken);
            ps.setLong(9, ledgerVersion);
            ps.setBigDecimal(10, principalApplied);
            ps.setBigDecimal(11, interestApplied);
            ps.setBigDecimal(12, remainingPrincipalAfter);
            ps.setBigDecimal(13, remainingInterestAfter);
            ps.setString(14, correlationId);
            ps.setTimestamp(15, Timestamp.from(occurredAt));
            ps.executeUpdate();
        }
    }

    private static int countRows(Connection conn, String tableName) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + tableName)) {
            assertThat(rs.next()).isTrue();
            return rs.getInt(1);
        }
    }
}
