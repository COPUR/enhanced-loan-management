package com.loanmanagement.runtime.repayment.validation;

import com.loanmanagement.runtime.repayment.audit.InMemoryRepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditEntry;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentLedgerStatus;
import com.loanmanagement.runtime.repayment.audit.RepaymentScheduleInstallment;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real PostgreSQL 17 FORCE RLS + DB-level CHECK constraints + append-only trigger verification
 * for V187__lend_repayment_input_validation_guards_rls.sql plus edge-guard branch coverage.
 */
class LoanRepaymentInputValidationPostgresRlsAndEdgeTest {

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T18:00:00Z"), ZoneOffset.UTC);
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 30);

    @Test
    void postgres17EnforcesForceRlsInputChecksSplitSumParityUniqueIdempotencyAndAppendOnlyRejectionAudit() throws Exception {
        String migrationSql = Files.readString(resolveMigrationPath());
        UUID loanId = UUID.randomUUID();
        UUID cmdId = UUID.randomUUID();
        UUID rejectionId = UUID.randomUUID();

        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres"))) {
            postgres.start();

            try (Connection conn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                try (Statement st = conn.createStatement()) {
                    st.execute(migrationSql);
                    st.execute("CREATE ROLE elms187_rls_app NOLOGIN NOSUPERUSER NOBYPASSRLS");
                    st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON "
                            + "loan_repayment_validated_commands, "
                            + "loan_repayment_validation_rejections "
                            + "TO elms187_rls_app");
                }

                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms187_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_A + "', true)");
                }

                // 1. Valid command with matching principal/interest split inserts cleanly
                insertValidatedCommand(conn, TENANT_A, cmdId, loanId, "idem-pg-187-001",
                        new BigDecimal("1050.00"), new BigDecimal("1000.00"), new BigDecimal("50.00"),
                        "AED", "DIRECT_DEBIT", "owner", "corr-pg-187-001", TODAY, 0L, "a".repeat(64));

                // 1b. Valid command with null split portions also inserts cleanly
                insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId, "idem-pg-187-002",
                        new BigDecimal("500.00"), null, null,
                        "AED", "BANK_TRANSFER", "repayment-service", "corr-pg-187-002", TODAY, 1L, "c".repeat(64));

                // 2. Duplicate (tenant_id, idempotency_key) rejected by UNIQUE constraint
                var spDup = conn.setSavepoint("dup_idem");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-187-001", new BigDecimal("1050.00"), new BigDecimal("1000.00"), new BigDecimal("50.00"),
                        "AED", "DIRECT_DEBIT", "owner", "corr-pg-187-dup", TODAY, 0L, "b".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spDup);

                // 3. Defense-in-depth DB CHECK constraints reject malformed inputs & split mismatches
                var spBadSplit = conn.setSavepoint("bad_split_sum");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-187-split", new BigDecimal("1050.00"), new BigDecimal("900.00"), new BigDecimal("50.00"),
                        "AED", "DIRECT_DEBIT", "owner", "corr-pg-187-split", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadSplit);

                var spHalfSplit = conn.setSavepoint("half_split");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-187-half", new BigDecimal("1050.00"), new BigDecimal("1000.00"), null,
                        "AED", "DIRECT_DEBIT", "owner", "corr-pg-187-half", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spHalfSplit);

                var spBadChannel = conn.setSavepoint("bad_channel");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-187-chan", new BigDecimal("100.00"), null, null,
                        "AED", "CRYPTO_WIRE", "owner", "corr-pg-187-chan", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadChannel);

                var spBadCap = conn.setSavepoint("bad_cap");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-187-cap", new BigDecimal("10000000.01"), null, null,
                        "AED", "DIRECT_DEBIT", "owner", "corr-pg-187-cap", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadCap);

                var spBadCcy = conn.setSavepoint("bad_ccy");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-187-ccy", new BigDecimal("100.00"), null, null,
                        "BTC", "DIRECT_DEBIT", "owner", "corr-pg-187-ccy", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadCcy);

                var spBadRole = conn.setSavepoint("bad_role");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-187-role", new BigDecimal("100.00"), null, null,
                        "AED", "DIRECT_DEBIT", "admin", "corr-pg-187-role", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadRole);

                // 4. Rejection audit log is append-only (UPDATE & DELETE rejected by trigger)
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_validation_rejections "
                                + "(tenant_id, id, loan_id, idempotency_key, violation_count, violation_codes, actor_role, correlation_id) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-bad-187', 2, 'SPLIT_SUM_MISMATCH,AMOUNT_SCALE_EXCEEDED', 'owner', 'corr-rej-1')")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, rejectionId.toString());
                    ps.setString(3, loanId.toString());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                var spUpd = conn.setSavepoint("rej_update_forbidden");
                assertThatThrownBy(() -> {
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate("UPDATE loan_repayment_validation_rejections SET violation_codes = 'TAMPERED'");
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spUpd);

                var spDel = conn.setSavepoint("rej_delete_forbidden");
                assertThatThrownBy(() -> {
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate("DELETE FROM loan_repayment_validation_rejections");
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spDel);

                assertThat(countRows(conn, "loan_repayment_validated_commands")).isEqualTo(2);
                assertThat(countRows(conn, "loan_repayment_validation_rejections")).isEqualTo(1);
                conn.commit();

                // 5. Tenant B sees 0 rows and cross-tenant write is rejected by FORCE RLS WITH CHECK
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms187_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_B + "', true)");
                }
                assertThat(countRows(conn, "loan_repayment_validated_commands")).isZero();
                assertThat(countRows(conn, "loan_repayment_validation_rejections")).isZero();

                var spCrossTenant = conn.setSavepoint("cross_tenant_write");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-187-xtenant", new BigDecimal("100.00"), null, null,
                        "AED", "DIRECT_DEBIT", "owner", "corr-pg-187-xt", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spCrossTenant);
                conn.commit();

                // 6. Unset tenant context fails closed (0 rows visible)
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms187_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '', true)");
                }
                assertThat(countRows(conn, "loan_repayment_validated_commands")).isZero();
                assertThat(countRows(conn, "loan_repayment_validation_rejections")).isZero();
                conn.commit();
            }
        }
    }

    @Test
    void validatorPolicyAndRecordEdgeGuardsCoverAllBranches() {
        RepaymentValidationPolicy defaultPolicy = RepaymentValidationPolicy.defaultPolicy();
        RepaymentInputValidator validator = new RepaymentInputValidator(defaultPolicy, FIXED_CLOCK);
        UUID loanId = UUID.randomUUID();

        // Null command
        assertThatThrownBy(() -> validator.validate(null))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> assertThat(((RepaymentInputValidationException) ex).hasCode("COMMAND_NULL")).isTrue());

        // Missing/blank fields across all inputs
        assertThatThrownBy(() -> validator.validate(new RawRepaymentCommand(
                null, " ", "", null, null, null, "", null, "", null, null, null)))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> {
                    RepaymentInputValidationException vex = (RepaymentInputValidationException) ex;
                    assertThat(vex.hasCode("TENANT_ID_MISSING")).isTrue();
                    assertThat(vex.hasCode("LOAN_ID_MISSING")).isTrue();
                    assertThat(vex.hasCode("IDEMPOTENCY_KEY_MISSING")).isTrue();
                    assertThat(vex.hasCode("AMOUNT_MISSING")).isTrue();
                    assertThat(vex.hasCode("CURRENCY_MISSING")).isTrue();
                    assertThat(vex.hasCode("PAYMENT_CHANNEL_MISSING")).isTrue();
                    assertThat(vex.hasCode("ACTOR_ROLE_MISSING")).isTrue();
                    assertThat(vex.hasCode("CORRELATION_ID_MISSING")).isTrue();
                    assertThat(vex.hasCode("VALUE_DATE_MISSING")).isTrue();
                    assertThat(vex.hasCode("EXPECTED_VERSION_MISSING")).isTrue();
                });

        // UUID 36-char non-hex, short/disallowed idempotency key, whitespace amount, invalid split formats,
        // invalid channel format, invalid actor role format, short/whitespace/bad correlation id
        assertThatThrownBy(() -> validator.validate(new RawRepaymentCommand(
                "zzzzzzzz-zzzz-zzzz-zzzz-zzzzzzzzzzzz",
                " " + loanId + " ",
                "short",
                " 100.00 ",
                " 50.00 ",
                "1e2",
                "AED",
                "bad-channel",
                "INVALID_ROLE!",
                "ab",
                TODAY,
                0L
        )))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> {
                    RepaymentInputValidationException vex = (RepaymentInputValidationException) ex;
                    assertThat(vex.hasCode("TENANT_ID_INVALID_UUID")).isTrue();
                    assertThat(vex.hasCode("LOAN_ID_INVALID_UUID")).isTrue();
                    assertThat(vex.hasCode("IDEMPOTENCY_KEY_LENGTH")).isTrue();
                    assertThat(vex.hasCode("AMOUNT_WHITESPACE")).isTrue();
                    assertThat(vex.hasCode("SPLIT_PRINCIPAL_WHITESPACE")).isTrue();
                    assertThat(vex.hasCode("SPLIT_INTEREST_FORMAT")).isTrue();
                    assertThat(vex.hasCode("PAYMENT_CHANNEL_FORMAT")).isTrue();
                    assertThat(vex.hasCode("ACTOR_ROLE_FORMAT")).isTrue();
                    assertThat(vex.hasCode("CORRELATION_ID_LENGTH")).isTrue();
                });

        // Disallowed chars in idempotencyKey and correlationId + whitespace correlationId
        assertThatThrownBy(() -> validator.validate(new RawRepaymentCommand(
                TENANT_A.toString(), loanId.toString(), "idem$bad!key", "100.00",
                null, null, "AED", "DIRECT_DEBIT", "owner", "corr bad id", TODAY, 0L)))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> {
                    RepaymentInputValidationException vex = (RepaymentInputValidationException) ex;
                    assertThat(vex.hasCode("IDEMPOTENCY_KEY_FORMAT")).isTrue();
                    assertThat(vex.hasCode("CORRELATION_ID_WHITESPACE")).isTrue();
                });

        assertThatThrownBy(() -> validator.validate(new RawRepaymentCommand(
                TENANT_A.toString(), loanId.toString(), "idem-valid-001", "100.00",
                null, null, "AED", "DIRECT_DEBIT", "owner", "corr$bad!id", TODAY, 0L)))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> assertThat(((RepaymentInputValidationException) ex).hasCode("CORRELATION_ID_FORMAT")).isTrue());

        // Custom policy min payment amount check & guard service custom policy constructor
        RepaymentValidationPolicy strictPolicy = new RepaymentValidationPolicy(
                new BigDecimal("10.00"),
                new BigDecimal("5000.00"),
                2,
                Set.of("AED"),
                Set.of("DIRECT_DEBIT"),
                Set.of("owner"),
                0,
                7,
                8,
                64
        );
        InMemoryRepaymentAuditStore store = new InMemoryRepaymentAuditStore();
        store.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A,
                loanId,
                "AED",
                new BigDecimal("1000.00"),
                new BigDecimal("1000.00"),
                new BigDecimal("50.00"),
                new BigDecimal("0.00"),
                new BigDecimal("0.00"),
                RepaymentLedgerStatus.ACTIVE,
                0L,
                0L,
                RepaymentAuditEntry.GENESIS_HASH,
                List.of(new RepaymentScheduleInstallment(
                        1,
                        new BigDecimal("1000.00"),
                        new BigDecimal("50.00"),
                        new BigDecimal("0.00"),
                        new BigDecimal("0.00")
                ))
        ));
        RepaymentValidationGuardService customService = new RepaymentValidationGuardService(store, strictPolicy, FIXED_CLOCK);
        assertThatThrownBy(() -> customService.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(), loanId.toString(), "idem-below-min", "5.00",
                null, null, "AED", "DIRECT_DEBIT", "owner", "corr-below-min", TODAY, 0L)))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> assertThat(((RepaymentInputValidationException) ex).hasCode("AMOUNT_BELOW_MINIMUM")).isTrue());

        // Policy constructor guard checks
        assertThatThrownBy(() -> new RepaymentValidationPolicy(
                BigDecimal.ZERO, new BigDecimal("100.00"), 2, Set.of("AED"), Set.of("DIRECT_DEBIT"), Set.of("owner"), 1, 30, 8, 128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentValidationPolicy(
                new BigDecimal("200.00"), new BigDecimal("100.00"), 2, Set.of("AED"), Set.of("DIRECT_DEBIT"), Set.of("owner"), 1, 30, 8, 128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 5, Set.of("AED"), Set.of("DIRECT_DEBIT"), Set.of("owner"), 1, 30, 8, 128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, Set.of(), Set.of("DIRECT_DEBIT"), Set.of("owner"), 1, 30, 8, 128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, Set.of("AED"), Set.of(), Set.of("owner"), 1, 30, 8, 128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, Set.of("AED"), Set.of("DIRECT_DEBIT"), Set.of(), 1, 30, 8, 128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, Set.of("AED"), Set.of("DIRECT_DEBIT"), Set.of("owner"), -1, 30, 8, 128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, Set.of("AED"), Set.of("DIRECT_DEBIT"), Set.of("owner"), 1, 30, 16, 8))
                .isInstanceOf(IllegalArgumentException.class);

        // Violation and Exception constructor guards
        assertThatThrownBy(() -> new RepaymentValidationViolation(" ", "CODE", "msg"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentInputValidationException(List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static void insertValidatedCommand(
            Connection conn,
            UUID tenantId,
            UUID id,
            UUID loanId,
            String idempotencyKey,
            BigDecimal paymentAmount,
            BigDecimal expectedPrincipalPortion,
            BigDecimal expectedInterestPortion,
            String currency,
            String paymentChannel,
            String actorRole,
            String correlationId,
            LocalDate paymentValueDate,
            long expectedVersion,
            String fingerprint
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO loan_repayment_validated_commands "
                        + "(tenant_id, id, loan_id, idempotency_key, payment_amount, "
                        + "expected_principal_portion, expected_interest_portion, currency, "
                        + "payment_channel, actor_role, correlation_id, payment_value_date, "
                        + "expected_version, command_fingerprint) "
                        + "VALUES (?::uuid, ?::uuid, ?::uuid, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, tenantId.toString());
            ps.setString(2, id.toString());
            ps.setString(3, loanId.toString());
            ps.setString(4, idempotencyKey);
            ps.setBigDecimal(5, paymentAmount);
            if (expectedPrincipalPortion == null) {
                ps.setNull(6, Types.NUMERIC);
            } else {
                ps.setBigDecimal(6, expectedPrincipalPortion);
            }
            if (expectedInterestPortion == null) {
                ps.setNull(7, Types.NUMERIC);
            } else {
                ps.setBigDecimal(7, expectedInterestPortion);
            }
            ps.setString(8, currency);
            ps.setString(9, paymentChannel);
            ps.setString(10, actorRole);
            ps.setString(11, correlationId);
            ps.setDate(12, Date.valueOf(paymentValueDate));
            ps.setLong(13, expectedVersion);
            ps.setString(14, fingerprint);
            ps.executeUpdate();
        }
    }

    private static int countRows(Connection conn, String table) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static Path resolveMigrationPath() throws IOException {
        Path p = Path.of("lending-runtime/src/main/resources/db/migration/V187__lend_repayment_input_validation_guards_rls.sql");
        if (Files.exists(p)) {
            return p;
        }
        p = Path.of("src/main/resources/db/migration/V187__lend_repayment_input_validation_guards_rls.sql");
        if (Files.exists(p)) {
            return p;
        }
        throw new IOException("V187 migration file not found");
    }
}
