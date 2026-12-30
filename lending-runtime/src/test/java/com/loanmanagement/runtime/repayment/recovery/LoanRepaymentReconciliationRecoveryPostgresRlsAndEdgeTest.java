package com.loanmanagement.runtime.repayment.recovery;

import com.loanmanagement.runtime.repayment.audit.InMemoryRepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditConflictException;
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
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real PostgreSQL 17 FORCE RLS, unique idempotency, state CHECK constraints, and append-only attempt trigger
 * verification for V191__lend_repayment_reconciliation_recovery_rls.sql plus edge-guard branch coverage.
 */
class LoanRepaymentReconciliationRecoveryPostgresRlsAndEdgeTest {

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Instant BASE_TIME = Instant.parse("2026-12-30T20:00:00Z");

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
    void postgres17EnforcesForceRlsAppendOnlyAttemptTriggerCheckConstraintsAndUniqueIdempotencyAcrossAllFourTables()
            throws Exception {
        String migrationSql = Files.readString(resolveMigrationPath());
        UUID recoveryId = UUID.randomUUID();
        UUID loanId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        UUID dlqId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();

        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))) {
            postgres.start();

            try (Connection conn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                try (Statement st = conn.createStatement()) {
                    st.execute(migrationSql);
                    st.execute("CREATE ROLE elms191_rls_app NOLOGIN NOSUPERUSER NOBYPASSRLS");
                    st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON "
                            + "loan_repayment_recovery_records, "
                            + "loan_repayment_recovery_attempts, "
                            + "loan_repayment_recovery_dead_letter, "
                            + "loan_repayment_recovery_outbox "
                            + "TO elms191_rls_app");
                }

                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms191_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_A + "', true)");
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_recovery_records "
                                + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, payment_amount, "
                                + "currency, status, attempts_used, downstream_reference, version, last_attempt_hash) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-pg-191-001', ?, 4300.00, 'AED', "
                                + "'RECOVERED', 3, 'dn-pg-ref-001', 1, ?)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, recoveryId.toString());
                    ps.setString(3, loanId.toString());
                    ps.setString(4, "b".repeat(64));
                    ps.setString(5, "a".repeat(64));
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                // Duplicate (tenant_id, idempotency_key) rejected by UNIQUE constraint
                var spDup = conn.setSavepoint("dup_idem");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_repayment_recovery_records "
                                    + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, payment_amount, "
                                    + "currency, status, attempts_used) "
                                    + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-pg-191-001', ?, 4300.00, 'AED', 'RECOVERED', 1)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.setString(3, loanId.toString());
                        ps.setString(4, "c".repeat(64));
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spDup);

                // Invalid status rejected by CHECK constraint
                var spStatus = conn.setSavepoint("bad_status");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_repayment_recovery_records "
                                    + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, payment_amount, "
                                    + "currency, status, attempts_used) "
                                    + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-pg-bad-status', ?, 100.00, 'AED', 'INVALID_STATE', 1)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.setString(3, loanId.toString());
                        ps.setString(4, "d".repeat(64));
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spStatus);

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_recovery_attempts "
                                + "(tenant_id, id, recovery_id, loan_id, attempt_number, outcome, error_code, "
                                + "backoff_millis, previous_hash, entry_hash) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, ?::uuid, 1, 'TRANSIENT_FAILURE', 'DOWNSTREAM_503', "
                                + "100, 'GENESIS', ?)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, attemptId.toString());
                    ps.setString(3, recoveryId.toString());
                    ps.setString(4, loanId.toString());
                    ps.setString(5, "a".repeat(64));
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                // Append-only trigger rejects UPDATE and DELETE on recovery attempts
                var spUpdate = conn.setSavepoint("attempt_update_forbidden");
                assertThatThrownBy(() -> {
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate("UPDATE loan_repayment_recovery_attempts SET error_code = 'TAMPERED'");
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spUpdate);

                var spDelete = conn.setSavepoint("attempt_delete_forbidden");
                assertThatThrownBy(() -> {
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate("DELETE FROM loan_repayment_recovery_attempts");
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spDelete);

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_recovery_dead_letter "
                                + "(tenant_id, id, recovery_id, loan_id, status, attempts_used, last_error_code, failure_reason) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, ?::uuid, 'RECOVERED', 3, '', 'RECOVERED_ON_REPLAY')")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, dlqId.toString());
                    ps.setString(3, recoveryId.toString());
                    ps.setString(4, loanId.toString());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_recovery_outbox "
                                + "(tenant_id, id, recovery_id, loan_id, event_type, payload) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, ?::uuid, 'evt.ln.loan.repayment-reconciliation-recovery-recorded.v1', '{\"status\":\"RECOVERED\"}'::jsonb)")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, outboxId.toString());
                    ps.setString(3, recoveryId.toString());
                    ps.setString(4, loanId.toString());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                assertThat(countRows(conn, "loan_repayment_recovery_records")).isEqualTo(1);
                assertThat(countRows(conn, "loan_repayment_recovery_attempts")).isEqualTo(1);
                assertThat(countRows(conn, "loan_repayment_recovery_dead_letter")).isEqualTo(1);
                assertThat(countRows(conn, "loan_repayment_recovery_outbox")).isEqualTo(1);
                conn.commit();

                // Tenant B sees 0 rows across all 4 tables and is rejected by WITH CHECK on cross-tenant write
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms191_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_B + "', true)");
                }
                assertThat(countRows(conn, "loan_repayment_recovery_records")).isZero();
                assertThat(countRows(conn, "loan_repayment_recovery_attempts")).isZero();
                assertThat(countRows(conn, "loan_repayment_recovery_dead_letter")).isZero();
                assertThat(countRows(conn, "loan_repayment_recovery_outbox")).isZero();

                var spCross = conn.setSavepoint("cross_tenant_write");
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = conn.prepareStatement(
                            "INSERT INTO loan_repayment_recovery_records "
                                    + "(tenant_id, id, loan_id, idempotency_key, payload_fingerprint, payment_amount, "
                                    + "currency, status, attempts_used) "
                                    + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-cross', ?, 100.00, 'AED', 'RECOVERED', 1)")) {
                        ps.setString(1, TENANT_A.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.setString(3, loanId.toString());
                        ps.setString(4, "e".repeat(64));
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spCross);
                conn.commit();

                // Unset app.current_tenant fails closed with 0 visible rows across all 4 tables
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms191_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '', true)");
                }
                assertThat(countRows(conn, "loan_repayment_recovery_records")).isZero();
                assertThat(countRows(conn, "loan_repayment_recovery_attempts")).isZero();
                assertThat(countRows(conn, "loan_repayment_recovery_dead_letter")).isZero();
                assertThat(countRows(conn, "loan_repayment_recovery_outbox")).isZero();
                conn.commit();
            }
        }
    }

    @Test
    void coversPolicyValidationRecordGuardsFailedReplayBranchesChainAnomaliesAndStoreIsolation() {
        // Policy validation guards
        assertThatThrownBy(() -> new RepaymentRecoveryPolicy(
                0, Duration.ofMillis(10), Duration.ofMillis(100), 1, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentRecoveryPolicy(
                1, Duration.ofMillis(-1), Duration.ofMillis(100), 1, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentRecoveryPolicy(
                1, Duration.ofMillis(200), Duration.ofMillis(100), 1, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentRecoveryPolicy(
                1, Duration.ofMillis(10), Duration.ofMillis(100), 0, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentRecoveryPolicy(
                1, Duration.ofMillis(10), Duration.ofMillis(100), 1, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentRecoveryPolicy(
                1, Duration.ofMillis(10), Duration.ofMillis(100), 1, Duration.ofSeconds(-5)))
                .isInstanceOf(IllegalArgumentException.class);

        RepaymentRecoveryPolicy zeroBackoffPolicy = new RepaymentRecoveryPolicy(
                3, Duration.ZERO, Duration.ZERO, 2, Duration.ofSeconds(5)
        );
        assertThat(zeroBackoffPolicy.backoffForAttempt(0)).isEqualTo(Duration.ZERO);
        assertThat(zeroBackoffPolicy.backoffForAttempt(1)).isEqualTo(Duration.ZERO);

        RepaymentRecoveryPolicy hugeBackoffPolicy = new RepaymentRecoveryPolicy(
                3, Duration.ofMillis(Long.MAX_VALUE / 4), Duration.ofMillis(Long.MAX_VALUE / 2), 2, Duration.ofSeconds(5)
        );
        assertThat(hugeBackoffPolicy.backoffForAttempt(10)).isEqualTo(Duration.ofMillis(Long.MAX_VALUE / 2));

        UUID loanId = UUID.randomUUID();
        UUID recoveryId = UUID.randomUUID();
        assertThatThrownBy(() -> new RepaymentRecoveryAttempt(
                UUID.randomUUID(), TENANT_A, recoveryId, loanId, 0,
                RepaymentRecoveryAttemptOutcome.SUCCEEDED, "", 0L, "GENESIS", "a".repeat(64), BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentRecoveryAttempt(
                UUID.randomUUID(), TENANT_A, recoveryId, loanId, 1,
                RepaymentRecoveryAttemptOutcome.SUCCEEDED, "", -1L, "GENESIS", "a".repeat(64), BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);

        RepaymentAuditRequest dummyReq = new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-guard", new BigDecimal("100.00"), "AED", "owner", "corr", 0L
        );
        assertThatThrownBy(() -> new RepaymentRecoveryDeadLetterRecord(
                UUID.randomUUID(), TENANT_A, recoveryId, loanId, dummyReq,
                RepaymentRecoveryStatus.DEAD_LETTERED, 0, "ERR", "reason", null, BASE_TIME, BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentRecoveryRecord(
                recoveryId, TENANT_A, loanId, "idem-guard", "f".repeat(64),
                RepaymentRecoveryStatus.DEAD_LETTERED, 0, null, null, null, 0L, "GENESIS", BASE_TIME, BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentRecoveryRecord(
                recoveryId, TENANT_A, loanId, "idem-guard", "f".repeat(64),
                RepaymentRecoveryStatus.DEAD_LETTERED, 1, null, null, null, -1L, "GENESIS", BASE_TIME, BASE_TIME))
                .isInstanceOf(IllegalArgumentException.class);

        // Service edge branches
        MutableClock clock = new MutableClock(BASE_TIME);
        InMemoryRepaymentAuditStore auditStore = new InMemoryRepaymentAuditStore();
        InMemoryRepaymentRecoveryStore recoveryStore = new InMemoryRepaymentRecoveryStore();
        RepaymentReconciliationAuditTrailService auditService =
                new RepaymentReconciliationAuditTrailService(auditStore, clock);

        AtomicReference<String> mode = new AtomicReference<>("TRANSIENT");
        RepaymentDownstreamGateway switchableGateway = (req, attempt) -> {
            switch (mode.get()) {
                case "TRANSIENT":
                    throw new TransientDownstreamException("DOWNSTREAM_503", "Transient outage");
                case "PERMANENT":
                    throw new PermanentDownstreamException("ACCOUNT_FROZEN", "Permanent block");
                default:
                    return "dn-ref-ok";
            }
        };

        RepaymentRecoveryPolicy policy = new RepaymentRecoveryPolicy(
                2, Duration.ofMillis(50), Duration.ofMillis(200), 2, Duration.ofSeconds(10)
        );
        RepaymentReconciliationRecoveryService service = new RepaymentReconciliationRecoveryService(
                auditService, auditStore, recoveryStore, switchableGateway, policy, clock
        );

        // Missing loan & paid-off loan pre-flight rejections
        assertThatThrownBy(() -> service.executeWithRecovery(dummyReq))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Loan not found");

        UUID paidLoanId = UUID.randomUUID();
        RepaymentScheduleInstallment paidInst = new RepaymentScheduleInstallment(
                1, new BigDecimal("1000.00"), new BigDecimal("50.00"),
                new BigDecimal("1000.00"), new BigDecimal("50.00")
        );
        auditStore.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, paidLoanId, "AED", new BigDecimal("1000.00"), BigDecimal.ZERO,
                new BigDecimal("50.00"), new BigDecimal("1000.00"), new BigDecimal("50.00"),
                RepaymentLedgerStatus.PAID_OFF, 1L, 0L, RepaymentAuditEntry.GENESIS_HASH, List.of(paidInst)
        ));
        assertThatThrownBy(() -> service.executeWithRecovery(new RepaymentAuditRequest(
                TENANT_A, paidLoanId, "idem-paid", new BigDecimal("10.00"), "AED", "owner", "corr", 1L)))
                .isInstanceOf(RepaymentBalanceDriftException.class)
                .hasMessageContaining("LOAN_ALREADY_PAID_OFF");

        // Seed active loan and trigger dead-letter + circuit OPEN
        RepaymentScheduleInstallment activeInst = new RepaymentScheduleInstallment(
                1, new BigDecimal("4000.00"), new BigDecimal("200.00"), BigDecimal.ZERO, BigDecimal.ZERO
        );
        auditStore.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, loanId, "AED", new BigDecimal("4000.00"), new BigDecimal("4000.00"),
                new BigDecimal("200.00"), BigDecimal.ZERO, BigDecimal.ZERO,
                RepaymentLedgerStatus.ACTIVE, 0L, 0L, RepaymentAuditEntry.GENESIS_HASH, List.of(activeInst)
        ));

        RepaymentAuditRequest dlqRequest = new RepaymentAuditRequest(
                TENANT_A, loanId, "idem-edge-dlq", new BigDecimal("1200.00"), "AED", "owner", "corr-edge", 0L
        );
        RepaymentRecoveryOutcome deadLettered = service.executeWithRecovery(dlqRequest);
        assertThat(deadLettered.status()).isEqualTo(RepaymentRecoveryStatus.DEAD_LETTERED);
        assertThat(recoveryStore.findDeadLetters(TENANT_A)).hasSize(1);
        assertThat(recoveryStore.findDeadLetters(TENANT_B)).isEmpty();

        // Re-submitting same dead-lettered idempotency key returns idempotently
        RepaymentRecoveryOutcome idemDlq = service.executeWithRecovery(dlqRequest);
        assertThat(idemDlq.replayed()).isTrue();
        assertThat(idemDlq.status()).isEqualTo(RepaymentRecoveryStatus.DEAD_LETTERED);

        // Dead-letter verification report is balanced & chain intact
        RepaymentRecoveryVerificationReport dlqReport =
                service.verifyRecoveryAuditTrail(TENANT_A, deadLettered.recoveryId());
        assertThat(dlqReport.attemptChainIntact()).isTrue();
        assertThat(dlqReport.ledgerReconciled()).isTrue();

        UUID deadLetterId = deadLettered.deadLetterRecord().deadLetterId();

        // Replay while circuit is still OPEN fails closed
        assertThatThrownBy(() -> service.replayDeadLetter(TENANT_A, deadLetterId, "owner", "corr-open"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("OPEN");

        // Cross-tenant & missing dead-letter / recovery lookups fail closed
        assertThatThrownBy(() -> service.replayDeadLetter(TENANT_B, deadLetterId, "owner", "corr-xt"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.replayDeadLetter(TENANT_A, UUID.randomUUID(), "owner", "corr-miss"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.compensateDeadLetter(TENANT_B, deadLetterId, "reason", "owner", "corr-xt"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.compensateDeadLetter(TENANT_A, UUID.randomUUID(), "reason", "owner", "corr-miss"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.compensateDeadLetter(TENANT_A, deadLetterId, " ", "owner", "corr-blank"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.verifyRecoveryAuditTrail(TENANT_B, deadLettered.recoveryId()))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.verifyRecoveryAuditTrail(TENANT_A, UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);

        // Advance past circuitOpenDuration -> half-open probe fails transiently -> circuit re-opens!
        clock.advance(Duration.ofSeconds(11));
        RepaymentRecoveryOutcome failedHalfOpenReplay =
                service.replayDeadLetter(TENANT_A, deadLetterId, "owner", "corr-half-open-fail");
        assertThat(failedHalfOpenReplay.status()).isEqualTo(RepaymentRecoveryStatus.DEAD_LETTERED);
        assertThat(failedHalfOpenReplay.attemptsUsed()).isEqualTo(3);
        assertThat(service.currentCircuitState(TENANT_A)).isEqualTo(CircuitBreakerState.OPEN);

        // Advance past circuitOpenDuration -> replay fails permanently -> stays DEAD_LETTERED
        clock.advance(Duration.ofSeconds(11));
        mode.set("PERMANENT");
        RepaymentRecoveryOutcome permFailedReplay =
                service.replayDeadLetter(TENANT_A, deadLetterId, "owner", "corr-perm-replay");
        assertThat(permFailedReplay.status()).isEqualTo(RepaymentRecoveryStatus.DEAD_LETTERED);
        assertThat(permFailedReplay.attemptsUsed()).isEqualTo(4);

        // Advance & heal downstream -> replay succeeds -> cannot compensate an already RECOVERED record
        clock.advance(Duration.ofSeconds(11));
        mode.set("OK");
        RepaymentRecoveryOutcome recovered =
                service.replayDeadLetter(TENANT_A, deadLetterId, "owner", "corr-ok-replay");
        assertThat(recovered.status()).isEqualTo(RepaymentRecoveryStatus.RECOVERED);
        assertThatThrownBy(() -> service.compensateDeadLetter(TENANT_A, deadLetterId, "late", "owner", "corr-late"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("RECOVERED");

        // Sequence gap & previousHash mismatch detection in verifyRecoveryAuditTrail
        UUID gapRecId = UUID.randomUUID();
        RepaymentRecoveryRecord gapRec = new RepaymentRecoveryRecord(
                gapRecId, TENANT_A, loanId, "idem-gap-rec", "f".repeat(64),
                RepaymentRecoveryStatus.DEAD_LETTERED, 1, null, null, null, 1L, "a".repeat(64), BASE_TIME, BASE_TIME
        );
        RepaymentRecoveryAttempt gapAttempt = new RepaymentRecoveryAttempt(
                UUID.randomUUID(), TENANT_A, gapRecId, loanId, 2,
                RepaymentRecoveryAttemptOutcome.TRANSIENT_FAILURE, "ERR", 50L,
                RepaymentRecoveryAttempt.GENESIS_HASH, "a".repeat(64), BASE_TIME
        );
        RepaymentRecoveryOutboxEvent dummyOutbox = new RepaymentRecoveryOutboxEvent(
                UUID.randomUUID(), TENANT_A, gapRecId, loanId,
                RepaymentRecoveryOutboxEvent.EVENT_TYPE, "{}", BASE_TIME
        );
        recoveryStore.commitRecoveryStateAtomically(gapRec, List.of(gapAttempt), null, dummyOutbox);
        RepaymentRecoveryVerificationReport gapReport = service.verifyRecoveryAuditTrail(TENANT_A, gapRecId);
        assertThat(gapReport.attemptChainIntact()).isFalse();
        assertThat(gapReport.brokenReason()).contains("sequence gap");

        UUID prevRecId = UUID.randomUUID();
        RepaymentRecoveryRecord prevRec = new RepaymentRecoveryRecord(
                prevRecId, TENANT_A, loanId, "idem-prev-rec", "f".repeat(64),
                RepaymentRecoveryStatus.DEAD_LETTERED, 1, null, null, null, 1L, "a".repeat(64), BASE_TIME, BASE_TIME
        );
        RepaymentRecoveryAttempt prevAttempt = new RepaymentRecoveryAttempt(
                UUID.randomUUID(), TENANT_A, prevRecId, loanId, 1,
                RepaymentRecoveryAttemptOutcome.TRANSIENT_FAILURE, "ERR", 50L,
                "WRONG_PREV", "a".repeat(64), BASE_TIME
        );
        recoveryStore.commitRecoveryStateAtomically(prevRec, List.of(prevAttempt), null, dummyOutbox);
        RepaymentRecoveryVerificationReport prevReport = service.verifyRecoveryAuditTrail(TENANT_A, prevRecId);
        assertThat(prevReport.attemptChainIntact()).isFalse();
        assertThat(prevReport.brokenReason()).contains("previousHash mismatch");

        // Concurrent duplicate idempotency key for distinct recoveryId fails closed
        RepaymentRecoveryRecord dupIdemRec = new RepaymentRecoveryRecord(
                UUID.randomUUID(), TENANT_A, loanId, "idem-prev-rec", "f".repeat(64),
                RepaymentRecoveryStatus.DEAD_LETTERED, 1, null, null, null, 1L, "a".repeat(64), BASE_TIME, BASE_TIME
        );
        assertThatThrownBy(() -> recoveryStore.commitRecoveryStateAtomically(
                dupIdemRec, List.of(), null, dummyOutbox))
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
                Path.of("lending-runtime/src/main/resources/db/migration/V191__lend_repayment_reconciliation_recovery_rls.sql"),
                Path.of("src/main/resources/db/migration/V191__lend_repayment_reconciliation_recovery_rls.sql"))) {
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IOException("Unable to locate V191__lend_repayment_reconciliation_recovery_rls.sql");
    }
}
