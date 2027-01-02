package com.loanmanagement.runtime.repayment.idempotency;

import com.loanmanagement.runtime.repayment.audit.InMemoryRepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditEntry;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditReceipt;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;
import com.loanmanagement.runtime.repayment.audit.RepaymentBalanceDriftException;
import com.loanmanagement.runtime.repayment.audit.RepaymentLedgerStatus;
import com.loanmanagement.runtime.repayment.audit.RepaymentReconciliationAuditTrailService;
import com.loanmanagement.runtime.repayment.audit.RepaymentScheduleInstallment;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real PostgreSQL 17 FORCE RLS, unique idempotency, CHECK constraints, and append-only event trigger
 * verification for V198__lend_repayment_reconciliation_idempotency_rls.sql plus edge-guard branch coverage.
 */
class LoanRepaymentReconciliationIdempotencyPostgresRlsAndEdgeTest {

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Instant BASE_TIME = Instant.parse("2027-01-02T03:00:00Z");

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        private MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    void postgres17EnforcesForceRlsAppendOnlyEventTriggerCheckConstraintsAndUniqueIdempotencyAcrossAllThreeTables()
            throws Exception {
        String migrationSql = Files.readString(resolveMigrationPath());
        UUID recordIdA = UUID.randomUUID();
        UUID recordIdB = UUID.randomUUID();
        UUID loanIdA = UUID.randomUUID();
        UUID loanIdB = UUID.randomUUID();
        UUID eventIdA = UUID.randomUUID();
        UUID outboxIdA = UUID.randomUUID();

        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))) {
            postgres.start();

            try (Connection conn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                try (Statement st = conn.createStatement()) {
                    st.execute(migrationSql);
                    st.execute("CREATE ROLE elms198_rls_app NOLOGIN NOSUPERUSER NOBYPASSRLS");
                    st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON "
                            + "loan_repayment_idempotency_records, "
                            + "loan_repayment_idempotency_events, "
                            + "loan_repayment_idempotency_outbox "
                            + "TO elms198_rls_app");
                }

                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms198_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_A + "', true)");
                }

                // Insert valid COMPLETED idempotency record for TENANT_A
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_idempotency_records "
                                + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, payment_amount, "
                                + "currency, status, replay_count, version, last_event_sequence, last_event_hash, "
                                + "completed_receipt_json, created_at, updated_at, expires_at, lease_expires_at) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-pg-198-001', ?, 4300.00, 'AED', "
                                + "'COMPLETED', 0, 1, 1, ?, '{\"repaymentId\":\"r1\"}'::jsonb, "
                                + "'2027-01-02T03:00:00Z'::timestamptz, '2027-01-02T03:00:00Z'::timestamptz, "
                                + "'2027-01-03T03:00:00Z'::timestamptz, '2027-01-02T03:00:30Z'::timestamptz)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, recordIdA.toString());
                    ps.setString(3, loanIdA.toString());
                    ps.setString(4, "b".repeat(64));
                    ps.setString(5, "a".repeat(64));
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                // Duplicate (tenant_id, idempotency_key) rejected by UNIQUE constraint
                var spDup = conn.setSavepoint("dup_idem");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_repayment_idempotency_records "
                                    + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, payment_amount, "
                                    + "currency, status, created_at, expires_at, lease_expires_at) "
                                    + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-pg-198-001', ?, 4300.00, 'AED', "
                                    + "'IN_PROGRESS', '2027-01-02T03:00:00Z'::timestamptz, "
                                    + "'2027-01-03T03:00:00Z'::timestamptz, '2027-01-02T03:00:30Z'::timestamptz)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.setString(3, loanIdA.toString());
                        ps.setString(4, "c".repeat(64));
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spDup);

                // Invalid status rejected by CHECK constraint
                var spBadStatus = conn.setSavepoint("bad_status");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_repayment_idempotency_records "
                                    + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, payment_amount, "
                                    + "currency, status, created_at, expires_at, lease_expires_at) "
                                    + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-pg-198-bad', ?, 100.00, 'AED', "
                                    + "'INVALID', '2027-01-02T03:00:00Z'::timestamptz, "
                                    + "'2027-01-03T03:00:00Z'::timestamptz, '2027-01-02T03:00:30Z'::timestamptz)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.setString(3, loanIdA.toString());
                        ps.setString(4, "d".repeat(64));
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spBadStatus);

                // Expiry <= created_at rejected by CHECK constraint
                var spBadExpiry = conn.setSavepoint("bad_expiry");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_repayment_idempotency_records "
                                    + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, payment_amount, "
                                    + "currency, status, created_at, expires_at, lease_expires_at) "
                                    + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-pg-198-exp', ?, 100.00, 'AED', "
                                    + "'IN_PROGRESS', '2027-01-02T03:00:00Z'::timestamptz, "
                                    + "'2027-01-02T03:00:00Z'::timestamptz, '2027-01-02T03:00:30Z'::timestamptz)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.setString(3, loanIdA.toString());
                        ps.setString(4, "e".repeat(64));
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spBadExpiry);

                // Insert valid event and outbox rows for TENANT_A
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_idempotency_events "
                                + "(tenant_id, id, record_id, loan_id, event_sequence, event_type, idempotency_key, "
                                + "payload_fingerprint, actor_role, correlation_id, detail, previous_hash, entry_hash) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, ?::uuid, 1, 'CLAIM_ACQUIRED', 'idem-pg-198-001', "
                                + "?, 'owner', 'corr-pg-1', 'Claimed', 'GENESIS', ?)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, eventIdA.toString());
                    ps.setString(3, recordIdA.toString());
                    ps.setString(4, loanIdA.toString());
                    ps.setString(5, "b".repeat(64));
                    ps.setString(6, "a".repeat(64));
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                // Append-only trigger rejects UPDATE and DELETE on loan_repayment_idempotency_events
                var spUpd = conn.setSavepoint("upd_event");
                assertThatThrownBy(() -> {
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate("UPDATE loan_repayment_idempotency_events SET detail = 'tampered'");
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spUpd);

                var spDel = conn.setSavepoint("del_event");
                assertThatThrownBy(() -> {
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate("DELETE FROM loan_repayment_idempotency_events");
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spDel);

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_idempotency_outbox "
                                + "(tenant_id, id, record_id, loan_id, payload) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, ?::uuid, '{\"status\":\"COMPLETED\"}'::jsonb)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, outboxIdA.toString());
                    ps.setString(3, recordIdA.toString());
                    ps.setString(4, loanIdA.toString());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                // Verify TENANT_A sees its 1 row in each of the 3 tables
                assertThat(countRows(conn, "loan_repayment_idempotency_records")).isEqualTo(1);
                assertThat(countRows(conn, "loan_repayment_idempotency_events")).isEqualTo(1);
                assertThat(countRows(conn, "loan_repayment_idempotency_outbox")).isEqualTo(1);

                // Switch to TENANT_B: TENANT_A rows are invisible, and same idempotency_key is allowed per-tenant
                try (Statement st = conn.createStatement()) {
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_B + "', true)");
                }
                assertThat(countRows(conn, "loan_repayment_idempotency_records")).isEqualTo(0);
                assertThat(countRows(conn, "loan_repayment_idempotency_events")).isEqualTo(0);
                assertThat(countRows(conn, "loan_repayment_idempotency_outbox")).isEqualTo(0);

                // Cross-tenant INSERT with TENANT_A while session is TENANT_B fails closed under FORCE RLS
                var spCross = conn.setSavepoint("cross_insert");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_repayment_idempotency_records "
                                    + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, payment_amount, "
                                    + "currency, status, created_at, expires_at, lease_expires_at) "
                                    + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-cross', ?, 100.00, 'AED', "
                                    + "'IN_PROGRESS', '2027-01-02T03:00:00Z'::timestamptz, "
                                    + "'2027-01-03T03:00:00Z'::timestamptz, '2027-01-02T03:00:30Z'::timestamptz)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.setString(3, loanIdA.toString());
                        ps.setString(4, "f".repeat(64));
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spCross);

                // Same idempotency_key for TENANT_B succeeds under composite UNIQUE (tenant_id, idempotency_key)
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_idempotency_records "
                                + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, payment_amount, "
                                + "currency, status, created_at, expires_at, lease_expires_at) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-pg-198-001', ?, 4300.00, 'AED', "
                                + "'COMPLETED', '2027-01-02T03:00:00Z'::timestamptz, "
                                + "'2027-01-03T03:00:00Z'::timestamptz, '2027-01-02T03:00:30Z'::timestamptz)")) {
                    ps.setString(1, TENANT_B.toString());
                    ps.setString(2, recordIdB.toString());
                    ps.setString(3, loanIdB.toString());
                    ps.setString(4, "b".repeat(64));
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }
                assertThat(countRows(conn, "loan_repayment_idempotency_records")).isEqualTo(1);

                // Unset app.current_tenant fails closed (0 rows visible across all 3 tables)
                try (Statement st = conn.createStatement()) {
                    st.execute("SELECT set_config('app.current_tenant', '', true)");
                }
                assertThat(countRows(conn, "loan_repayment_idempotency_records")).isEqualTo(0);
                assertThat(countRows(conn, "loan_repayment_idempotency_events")).isEqualTo(0);
                assertThat(countRows(conn, "loan_repayment_idempotency_outbox")).isEqualTo(0);

                conn.commit();
            }
        }
    }

    @Test
    void exercisesPolicyBoundsPreFlightGuardsExpireLifecycleChainFailureReasonsAndConcurrentRace() {
        // Policy validation guards
        assertThatThrownBy(() -> new RepaymentIdempotencyPolicy(Duration.ZERO, Duration.ofSeconds(10), 5, 64))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentIdempotencyPolicy(Duration.ofHours(1), Duration.ZERO, 5, 64))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentIdempotencyPolicy(Duration.ofSeconds(10), Duration.ofSeconds(20), 5, 64))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentIdempotencyPolicy(Duration.ofHours(1), Duration.ofSeconds(10), 0, 64))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentIdempotencyPolicy(Duration.ofHours(1), Duration.ofSeconds(10), 5, 4))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentIdempotencyPolicy(Duration.ofHours(1), Duration.ofSeconds(10), 5, 256))
                .isInstanceOf(IllegalArgumentException.class);

        RepaymentIdempotencyExpiredException expEx =
                new RepaymentIdempotencyExpiredException("IDEMPOTENCY_KEY_EXPIRED", "expired");
        assertThat(expEx.errorCode()).isEqualTo("IDEMPOTENCY_KEY_EXPIRED");

        // Record & event & outcome constructor guards
        assertThatThrownBy(() -> new RepaymentIdempotencyEvent(
                UUID.randomUUID(), TENANT_A, UUID.randomUUID(), UUID.randomUUID(), 0L,
                RepaymentIdempotencyEventType.CLAIM_ACQUIRED, "k", "fp", "owner", "c", "d", "GENESIS", "h", BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentIdempotencyRecord(
                UUID.randomUUID(), TENANT_A, UUID.randomUUID(), "k", "fp", new BigDecimal("10.00"), "AED",
                RepaymentIdempotencyStatus.IN_PROGRESS, -1, 0L, 0L, "GENESIS",
                BASE_TIME, BASE_TIME, BASE_TIME.plusSeconds(10), BASE_TIME.plusSeconds(5), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentIdempotencyRecord(
                UUID.randomUUID(), TENANT_A, UUID.randomUUID(), "k", "fp", new BigDecimal("10.00"), "AED",
                RepaymentIdempotencyStatus.IN_PROGRESS, 0, -1L, 0L, "GENESIS",
                BASE_TIME, BASE_TIME, BASE_TIME.plusSeconds(10), BASE_TIME.plusSeconds(5), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentIdempotencyRecord(
                UUID.randomUUID(), TENANT_A, UUID.randomUUID(), "k", "fp", new BigDecimal("10.00"), "AED",
                RepaymentIdempotencyStatus.IN_PROGRESS, 0, 0L, -1L, "GENESIS",
                BASE_TIME, BASE_TIME, BASE_TIME.plusSeconds(10), BASE_TIME.plusSeconds(5), null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentIdempotencyRecord(
                UUID.randomUUID(), TENANT_A, UUID.randomUUID(), "k", "fp", new BigDecimal("10.00"), "AED",
                RepaymentIdempotencyStatus.IN_PROGRESS, 0, 0L, 0L, "GENESIS",
                BASE_TIME, BASE_TIME, BASE_TIME, BASE_TIME.plusSeconds(5), null))
                .isInstanceOf(IllegalArgumentException.class);

        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentIdempotencyStore idempotencyStore = new InMemoryRepaymentIdempotencyStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, clock);
        RepaymentIdempotencyPolicy policy = new RepaymentIdempotencyPolicy(
                Duration.ofHours(1), Duration.ofSeconds(30), 5, 32
        );
        RepaymentReconciliationIdempotencyService service = new RepaymentReconciliationIdempotencyService(
                auditService, auditStore, idempotencyStore, policy, clock
        );

        UUID loanId = UUID.randomUUID();
        auditStore.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, loanId, "AED",
                new BigDecimal("1000.00"), new BigDecimal("1000.00"), new BigDecimal("100.00"),
                BigDecimal.ZERO, BigDecimal.ZERO, RepaymentLedgerStatus.ACTIVE, 0L, 0L,
                RepaymentAuditEntry.GENESIS_HASH,
                List.of(new RepaymentScheduleInstallment(1, new BigDecimal("1000.00"), new BigDecimal("100.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO))
        ));

        // Key length & pattern guards
        assertThatThrownBy(() -> service.executeIdempotently(new RepaymentAuditRequest(
                TENANT_A, loanId, "a".repeat(33), new BigDecimal("100.00"), "AED", "owner", "c1", 0L)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.executeIdempotently(new RepaymentAuditRequest(
                TENANT_A, loanId, "bad key with spaces", new BigDecimal("100.00"), "AED", "owner", "c1", 0L)))
                .isInstanceOf(IllegalArgumentException.class);

        // Missing loan & currency mismatch
        assertThatThrownBy(() -> service.executeIdempotently(new RepaymentAuditRequest(
                TENANT_A, UUID.randomUUID(), "idem-missing-loan", new BigDecimal("100.00"), "AED", "owner", "c1", 0L)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.executeIdempotently(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-bad-ccy", new BigDecimal("100.00"), "USD", "owner", "c1", 0L)))
                .isInstanceOf(IllegalArgumentException.class);

        // Schedule mismatch & interest mismatch & negative remaining principal pre-flight drift
        UUID negLoanId = UUID.randomUUID();
        auditStore.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, negLoanId, "AED",
                new BigDecimal("1000.00"), new BigDecimal("-10.00"), new BigDecimal("100.00"),
                new BigDecimal("1010.00"), BigDecimal.ZERO, RepaymentLedgerStatus.ACTIVE, 0L, 0L,
                RepaymentAuditEntry.GENESIS_HASH,
                List.of(new RepaymentScheduleInstallment(1, new BigDecimal("1000.00"), new BigDecimal("100.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO))
        ));
        assertThatThrownBy(() -> service.executeIdempotently(new RepaymentAuditRequest(
                TENANT_A, negLoanId, "idem-neg-bal", new BigDecimal("10.00"), "AED", "owner", "c1", 0L)))
                .isInstanceOf(RepaymentBalanceDriftException.class);

        UUID schedMismatchId = UUID.randomUUID();
        auditStore.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, schedMismatchId, "AED",
                new BigDecimal("1000.00"), new BigDecimal("1000.00"), new BigDecimal("100.00"),
                BigDecimal.ZERO, BigDecimal.ZERO, RepaymentLedgerStatus.ACTIVE, 0L, 0L,
                RepaymentAuditEntry.GENESIS_HASH,
                List.of(new RepaymentScheduleInstallment(1, new BigDecimal("900.00"), new BigDecimal("100.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO))
        ));
        assertThatThrownBy(() -> service.executeIdempotently(new RepaymentAuditRequest(
                TENANT_A, schedMismatchId, "idem-sched-mismatch", new BigDecimal("10.00"), "AED", "owner", "c1", 0L)))
                .isInstanceOf(RepaymentBalanceDriftException.class);

        UUID intMismatchId = UUID.randomUUID();
        auditStore.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, intMismatchId, "AED",
                new BigDecimal("1000.00"), new BigDecimal("1000.00"), new BigDecimal("100.00"),
                BigDecimal.ZERO, BigDecimal.ZERO, RepaymentLedgerStatus.ACTIVE, 0L, 0L,
                RepaymentAuditEntry.GENESIS_HASH,
                List.of(new RepaymentScheduleInstallment(1, new BigDecimal("1000.00"), new BigDecimal("50.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO))
        ));
        assertThatThrownBy(() -> service.executeIdempotently(new RepaymentAuditRequest(
                TENANT_A, intMismatchId, "idem-int-mismatch", new BigDecimal("10.00"), "AED", "owner", "c1", 0L)))
                .isInstanceOf(RepaymentBalanceDriftException.class);

        // Pay off loan completely, verify PAID_OFF guard
        RepaymentIdempotencyOutcome paidOff = service.executeIdempotently(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-payoff-001", new BigDecimal("1100.00"), "AED", "owner", "c-payoff", 0L
        ));
        assertThat(paidOff.repaymentReceipt().loanStatusAfter()).isEqualTo(RepaymentLedgerStatus.PAID_OFF);
        assertThat(service.findRecord(TENANT_A, "idem-payoff-001")).isPresent();
        assertThat(idempotencyStore.findOutboxEvents(TENANT_A)).hasSize(2);

        assertThatThrownBy(() -> service.executeIdempotently(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-after-payoff", new BigDecimal("10.00"), "AED", "owner", "c-after", 1L)))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("LOAN_ALREADY_PAID_OFF");

        // expireKey guards (premature expiry, blank actor/corr, missing key, idempotent re-expiry, REJECTED/EXPIRED replay)
        assertThatThrownBy(() -> service.expireKey(TENANT_A, "idem-payoff-001", " ", "c"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.expireKey(TENANT_A, "idem-payoff-001", "owner", " "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.expireKey(TENANT_A, "idem-nonexistent", "owner", "c"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.expireKey(TENANT_A, "idem-payoff-001", "owner", "c-early"))
                .isInstanceOf(IllegalStateException.class);

        clock.advance(Duration.ofHours(2));
        RepaymentIdempotencyRecord exp1 = service.expireKey(TENANT_A, "idem-payoff-001", "owner", "c-exp-1");
        RepaymentIdempotencyRecord exp2 = service.expireKey(TENANT_A, "idem-payoff-001", "owner", "c-exp-2");
        assertThat(exp1.status()).isEqualTo(RepaymentIdempotencyStatus.EXPIRED);
        assertThat(exp2.version()).isEqualTo(exp1.version());

        // Replay of EXPIRED record throws IDEMPOTENCY_KEY_EXPIRED
        assertThatThrownBy(() -> service.executeIdempotently(new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-payoff-001", new BigDecimal("1100.00"), "AED", "owner", "c-reexp", 0L)))
                .isInstanceOf(RepaymentIdempotencyExpiredException.class);

        // Seed REJECTED record and verify replay + expireKey guard
        RepaymentAuditRequest rejReq = new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-rejected-001", new BigDecimal("100.00"), "AED", "owner", "c-rej", 1L);
        String rejFp = RepaymentReconciliationIdempotencyService.computePayloadFingerprint(rejReq);
        UUID rejId = UUID.randomUUID();
        RepaymentIdempotencyRecord rejRec = new RepaymentIdempotencyRecord(
                rejId, TENANT_A, loanId, "idem-rejected-001", rejFp, new BigDecimal("100.00"), "AED",
                RepaymentIdempotencyStatus.REJECTED, 0, 0L, 0L, "GENESIS",
                BASE_TIME, BASE_TIME, BASE_TIME.plusSeconds(60), BASE_TIME.plusSeconds(30), null
        );
        idempotencyStore.seedRecord(rejRec, List.of());
        assertThatThrownBy(() -> service.executeIdempotently(rejReq))
                .isInstanceOf(RepaymentIdempotencyConflictException.class);
        assertThatThrownBy(() -> service.expireKey(TENANT_A, "idem-rejected-001", "owner", "c-exp-rej"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(service.verifyIdempotencyAuditAndReconcile(TENANT_A, rejId).eventChainIntact()).isFalse();

        // Missing record verification & tamper/chain-error branches
        assertThatThrownBy(() -> service.verifyIdempotencyAuditAndReconcile(TENANT_A, UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> idempotencyStore.replaceEventForTamperTest(TENANT_A, paidOff.recordId(), 99, null))
                .isInstanceOf(IllegalArgumentException.class);

        // Test sequence gap & previousHash mismatch & count mismatch
        RepaymentIdempotencyEvent origFirst = idempotencyStore.findEvents(TENANT_A, paidOff.recordId()).get(0);
        idempotencyStore.replaceEventForTamperTest(TENANT_A, paidOff.recordId(), 0, new RepaymentIdempotencyEvent(
                origFirst.eventId(), origFirst.tenantId(), origFirst.recordId(), origFirst.loanId(),
                2L, origFirst.eventType(), origFirst.idempotencyKey(), origFirst.payloadFingerprint(),
                origFirst.actorRole(), origFirst.correlationId(), origFirst.detail(),
                origFirst.previousHash(), origFirst.entryHash(), origFirst.recordedAt()
        ));
        assertThat(service.verifyIdempotencyAuditAndReconcile(TENANT_A, paidOff.recordId()).failureReason())
                .contains("Sequence gap");

        idempotencyStore.replaceEventForTamperTest(TENANT_A, paidOff.recordId(), 0, new RepaymentIdempotencyEvent(
                origFirst.eventId(), origFirst.tenantId(), origFirst.recordId(), origFirst.loanId(),
                1L, origFirst.eventType(), origFirst.idempotencyKey(), origFirst.payloadFingerprint(),
                origFirst.actorRole(), origFirst.correlationId(), origFirst.detail(),
                "WRONG_PREV", origFirst.entryHash(), origFirst.recordedAt()
        ));
        assertThat(service.verifyIdempotencyAuditAndReconcile(TENANT_A, paidOff.recordId()).failureReason())
                .contains("Previous hash mismatch");

        // Store optimistic lock & missing record guards
        assertThatThrownBy(() -> idempotencyStore.commitTransitionAtomically(exp1, 999L, origFirst, paidOff.outboxEvent()))
                .isInstanceOf(OptimisticLockingFailureException.class);
        assertThatThrownBy(() -> idempotencyStore.recordRejectedAuditEvent(exp1, 999L, origFirst))
                .isInstanceOf(OptimisticLockingFailureException.class);
        assertThat(idempotencyStore.findEvents(TENANT_A, UUID.randomUUID())).isEmpty();
        assertThat(idempotencyStore.findOutboxEvents(TENANT_B)).isEmpty();

        // Outcome negative replayCount guard
        assertThatThrownBy(() -> new RepaymentIdempotencyOutcome(
                paidOff.recordId(), TENANT_A, loanId, "k", RepaymentIdempotencyStatus.COMPLETED,
                false, -1, "fp", paidOff.repaymentReceipt(), origFirst, paidOff.outboxEvent()))
                .isInstanceOf(IllegalArgumentException.class);

        // Simulated concurrent race where tryAcquireClaim returns false because another thread just completed
        UUID raceLoanId = UUID.randomUUID();
        auditStore.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, raceLoanId, "AED",
                new BigDecimal("1000.00"), new BigDecimal("1000.00"), new BigDecimal("100.00"),
                BigDecimal.ZERO, BigDecimal.ZERO, RepaymentLedgerStatus.ACTIVE, 0L, 0L,
                RepaymentAuditEntry.GENESIS_HASH,
                List.of(new RepaymentScheduleInstallment(1, new BigDecimal("1000.00"), new BigDecimal("100.00"),
                        BigDecimal.ZERO, BigDecimal.ZERO))
        ));
        RepaymentAuditRequest raceReq = new RepaymentAuditRequest(
                TENANT_A, raceLoanId, "idem-race-001", new BigDecimal("1100.00"), "AED", "owner", "c-race", 0L);
        InMemoryRepaymentIdempotencyStore backing = new InMemoryRepaymentIdempotencyStore();
        AtomicBoolean raceSimulated = new AtomicBoolean(false);
        RepaymentIdempotencyStore racingStore = new RepaymentIdempotencyStore() {
            @Override
            public Optional<RepaymentIdempotencyRecord> findByKey(UUID tenantId, String idempotencyKey) {
                return backing.findByKey(tenantId, idempotencyKey);
            }

            @Override
            public Optional<RepaymentIdempotencyRecord> findById(UUID tenantId, UUID recordId) {
                return backing.findById(tenantId, recordId);
            }

            @Override
            public boolean existsRecordInAnyTenant(UUID recordId) {
                return backing.existsRecordInAnyTenant(recordId);
            }

            @Override
            public boolean tryAcquireClaim(
                    RepaymentIdempotencyRecord claimRecord,
                    RepaymentIdempotencyEvent claimEvent,
                    RepaymentIdempotencyOutboxEvent outboxEvent
            ) {
                if (raceSimulated.compareAndSet(false, true)) {
                    RepaymentAuditReceipt winnerReceipt = auditService.recordAndApplyRepayment(raceReq);
                    RepaymentIdempotencyRecord winnerRecord = new RepaymentIdempotencyRecord(
                            claimRecord.recordId(), claimRecord.tenantId(), claimRecord.loanId(),
                            claimRecord.idempotencyKey(), claimRecord.payloadFingerprint(),
                            claimRecord.paymentAmount(), claimRecord.currency(),
                            RepaymentIdempotencyStatus.COMPLETED, 0, 1L, 1L, claimEvent.entryHash(),
                            claimRecord.createdAt(), claimRecord.updatedAt(),
                            claimRecord.expiresAt(), claimRecord.leaseExpiresAt(), winnerReceipt
                    );
                    backing.seedRecord(winnerRecord, List.of(claimEvent));
                    return false;
                }
                return backing.tryAcquireClaim(claimRecord, claimEvent, outboxEvent);
            }

            @Override
            public RepaymentIdempotencyRecord commitTransitionAtomically(
                    RepaymentIdempotencyRecord updatedRecord, long expectedVersion,
                    RepaymentIdempotencyEvent event, RepaymentIdempotencyOutboxEvent outboxEvent) {
                return backing.commitTransitionAtomically(updatedRecord, expectedVersion, event, outboxEvent);
            }

            @Override
            public RepaymentIdempotencyRecord recordRejectedAuditEvent(
                    RepaymentIdempotencyRecord updatedRecord, long expectedVersion,
                    RepaymentIdempotencyEvent rejectionEvent) {
                return backing.recordRejectedAuditEvent(updatedRecord, expectedVersion, rejectionEvent);
            }

            @Override
            public List<RepaymentIdempotencyEvent> findEvents(UUID tenantId, UUID recordId) {
                return backing.findEvents(tenantId, recordId);
            }

            @Override
            public List<RepaymentIdempotencyOutboxEvent> findOutboxEvents(UUID tenantId) {
                return backing.findOutboxEvents(tenantId);
            }
        };
        RepaymentReconciliationIdempotencyService racingService = new RepaymentReconciliationIdempotencyService(
                auditService, auditStore, racingStore, policy, clock
        );
        RepaymentIdempotencyOutcome raceOutcome = racingService.executeIdempotently(raceReq);
        assertThat(raceOutcome.replayed()).isTrue();
        assertThat(raceOutcome.replayCount()).isEqualTo(1);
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
                + "V198__lend_repayment_reconciliation_idempotency_rls.sql";
        for (Path root : List.of(Path.of("."), Path.of(".."), Path.of("../.."))) {
            Path candidate = root.resolve(rel).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        return Path.of(rel);
    }
}
