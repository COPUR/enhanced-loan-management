package com.loanmanagement.runtime.repayment.validation;

import com.loanmanagement.runtime.repayment.audit.InMemoryRepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditEntry;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentLedgerStatus;
import com.loanmanagement.runtime.repayment.audit.RepaymentScheduleInstallment;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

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
 * for V202__lend_repayment_reconciliation_input_validation_guards_rls.sql plus edge-guard branch coverage.
 */
class LoanRepaymentReconciliationInputValidationPostgresRlsAndEdgeTest {

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2027-01-02T11:30:00Z"), ZoneOffset.UTC);
    private static final LocalDate TODAY = LocalDate.of(2027, 1, 2);

    @Test
    @SuppressWarnings("deprecation")
    void postgres17EnforcesForceRlsInputChecksUniqueIdempotencyAndAppendOnlyRejectionAudit() throws Exception {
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
                    st.execute("CREATE ROLE elms202_rls_app NOLOGIN NOSUPERUSER NOBYPASSRLS");
                    st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON "
                            + "loan_repayment_validated_commands, "
                            + "loan_repayment_validation_rejections "
                            + "TO elms202_rls_app");
                }

                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms202_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_A + "', true)");
                }

                // 1. Valid command inserts cleanly
                insertValidatedCommand(conn, TENANT_A, cmdId, loanId, "idem-pg-202-001",
                        new BigDecimal("4300.00"), "AED", "BANK_TRANSFER", "PAYER-REF-PG-001",
                        "owner", "corr-pg-202-001", TODAY, 0L, "a".repeat(64));

                // 2. Duplicate (tenant_id, idempotency_key) rejected by UNIQUE constraint
                var spDup = conn.setSavepoint("dup_idem");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-202-001", new BigDecimal("4300.00"), "AED", "BANK_TRANSFER", "PAYER-REF-PG-001",
                        "owner", "corr-pg-202-002", TODAY, 0L, "b".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spDup);

                // 3. Defense-in-depth DB CHECK constraints reject malformed inputs
                var spBadKey = conn.setSavepoint("bad_idem_key");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "bad key; DROP", new BigDecimal("100.00"), "AED", "BANK_TRANSFER", "PAYER-REF-PG-001",
                        "owner", "corr-pg-202-003", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadKey);

                var spBadCap = conn.setSavepoint("bad_cap");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-202-cap", new BigDecimal("10000000.01"), "AED", "BANK_TRANSFER", "PAYER-REF-PG-001",
                        "owner", "corr-pg-202-004", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadCap);

                var spBadCcy = conn.setSavepoint("bad_ccy");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-202-ccy", new BigDecimal("100.00"), "BTC", "BANK_TRANSFER", "PAYER-REF-PG-001",
                        "owner", "corr-pg-202-005", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadCcy);

                var spBadChannel = conn.setSavepoint("bad_channel");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-202-chan", new BigDecimal("100.00"), "AED", "CASH_DROP", "PAYER-REF-PG-001",
                        "owner", "corr-pg-202-006", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadChannel);

                var spBadPayerRef = conn.setSavepoint("bad_payer_ref");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-202-ref", new BigDecimal("100.00"), "AED", "BANK_TRANSFER", "bad ref!",
                        "owner", "corr-pg-202-007", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadPayerRef);

                var spBadRole = conn.setSavepoint("bad_role");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-202-role", new BigDecimal("100.00"), "AED", "BANK_TRANSFER", "PAYER-REF-PG-001",
                        "admin", "corr-pg-202-008", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadRole);

                // 4. Append-only validation rejection audit log forbids UPDATE and DELETE
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_repayment_validation_rejections "
                                + "(tenant_id, id, loan_id, idempotency_key, violation_count, violation_codes, actor_role, correlation_id) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
                    ps.setObject(1, TENANT_A);
                    ps.setObject(2, rejectionId);
                    ps.setObject(3, loanId);
                    ps.setString(4, "idem-pg-202-bad");
                    ps.setInt(5, 2);
                    ps.setString(6, "AMOUNT_SCALE_EXCEEDED,PAYMENT_CHANNEL_NOT_ALLOWED");
                    ps.setString(7, "owner");
                    ps.setString(8, "corr-pg-202-rej");
                    ps.executeUpdate();
                }

                var spUpd = conn.setSavepoint("upd_rej");
                assertThatThrownBy(() -> {
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate("UPDATE loan_repayment_validation_rejections SET violation_count = 99");
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spUpd);

                var spDel = conn.setSavepoint("del_rej");
                assertThatThrownBy(() -> {
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate("DELETE FROM loan_repayment_validation_rejections");
                    }
                }).isInstanceOf(SQLException.class);
                conn.rollback(spDel);

                // 5. Cross-tenant RLS isolation: Tenant B sees 0 rows and cannot insert for Tenant A
                try (Statement st = conn.createStatement()) {
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_B + "', true)");
                }
                assertThat(countRows(conn, "loan_repayment_validated_commands")).isZero();
                assertThat(countRows(conn, "loan_repayment_validation_rejections")).isZero();

                var spCrossInsert = conn.setSavepoint("cross_insert");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-202-xtenant", new BigDecimal("100.00"), "AED", "BANK_TRANSFER", "PAYER-REF-PG-001",
                        "owner", "corr-pg-202-xt", TODAY, 0L, "c".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spCrossInsert);

                // 6. Fail-closed when app.current_tenant is cleared
                try (Statement st = conn.createStatement()) {
                    st.execute("SELECT set_config('app.current_tenant', '', true)");
                }
                assertThat(countRows(conn, "loan_repayment_validated_commands")).isZero();
                assertThat(countRows(conn, "loan_repayment_validation_rejections")).isZero();

                conn.commit();
            }
        }
    }

    @Test
    void coversAllValidatorPolicyAndRecordEdgeBranches() {
        RepaymentInputValidator validator =
                new RepaymentInputValidator(RepaymentValidationPolicy.defaultPolicy(), FIXED_CLOCK);

        // Null command
        assertThatThrownBy(() -> validator.validate(null))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> {
                    RepaymentInputValidationException vex = (RepaymentInputValidationException) ex;
                    assertThat(vex.violations()).hasSize(1);
                    assertThat(vex.violationCodes()).containsExactly("COMMAND_NULL");
                });

        // All missing / null fields
        assertThatThrownBy(() -> validator.validate(new RawRepaymentCommand(
                null, " ", "", null, " ", null, "", " ", null, null, null
        )))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> {
                    RepaymentInputValidationException vex = (RepaymentInputValidationException) ex;
                    assertThat(vex.hasCode("TENANT_ID_MISSING")).isTrue();
                    assertThat(vex.hasCode("LOAN_ID_MISSING")).isTrue();
                    assertThat(vex.hasCode("IDEMPOTENCY_KEY_MISSING")).isTrue();
                    assertThat(vex.hasCode("AMOUNT_MISSING")).isTrue();
                    assertThat(vex.hasCode("CURRENCY_MISSING")).isTrue();
                    assertThat(vex.hasCode("PAYMENT_CHANNEL_MISSING")).isTrue();
                    assertThat(vex.hasCode("PAYER_REFERENCE_MISSING")).isTrue();
                    assertThat(vex.hasCode("ACTOR_ROLE_MISSING")).isTrue();
                    assertThat(vex.hasCode("CORRELATION_ID_MISSING")).isTrue();
                    assertThat(vex.hasCode("VALUE_DATE_MISSING")).isTrue();
                    assertThat(vex.hasCode("EXPECTED_VERSION_MISSING")).isTrue();
                });

        // Invalid 36-char non-UUID, short key, scientific notation, disallowed currency, bad channel format,
        // short payerRef, bad role format, whitespace correlation, future date beyond horizon
        assertThatThrownBy(() -> validator.validate(new RawRepaymentCommand(
                "zzzzzzzz-zzzz-zzzz-zzzz-zzzzzzzzzzzz",
                " " + TENANT_A + " ",
                "short",
                "1e3",
                "JPY",
                "bank_transfer",
                "ab",
                "OWNER_CAPS",
                "corr bad",
                TODAY.plusDays(45),
                0L
        )))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> {
                    RepaymentInputValidationException vex = (RepaymentInputValidationException) ex;
                    assertThat(vex.hasCode("TENANT_ID_INVALID_UUID")).isTrue();
                    assertThat(vex.hasCode("LOAN_ID_INVALID_UUID")).isTrue();
                    assertThat(vex.hasCode("IDEMPOTENCY_KEY_LENGTH")).isTrue();
                    assertThat(vex.hasCode("AMOUNT_FORMAT")).isTrue();
                    assertThat(vex.hasCode("CURRENCY_NOT_ALLOWED")).isTrue();
                    assertThat(vex.hasCode("PAYMENT_CHANNEL_FORMAT")).isTrue();
                    assertThat(vex.hasCode("PAYER_REFERENCE_LENGTH")).isTrue();
                    assertThat(vex.hasCode("ACTOR_ROLE_FORMAT")).isTrue();
                    assertThat(vex.hasCode("CORRELATION_ID_WHITESPACE")).isTrue();
                    assertThat(vex.hasCode("VALUE_DATE_TOO_FAR_FUTURE")).isTrue();
                });

        // Disallowed chars in idempotencyKey, payerReference, correlationId; whitespace amount; non-positive; cap exceeded
        assertThatThrownBy(() -> validator.validate(new RawRepaymentCommand(
                TENANT_A.toString(),
                UUID.randomUUID().toString(),
                "idem-bad!@#$-key",
                " 100.00 ",
                "AED",
                "BANK_TRANSFER",
                "REF$BAD!",
                "owner",
                "corr$bad!",
                TODAY,
                0L
        )))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> {
                    RepaymentInputValidationException vex = (RepaymentInputValidationException) ex;
                    assertThat(vex.hasCode("IDEMPOTENCY_KEY_FORMAT")).isTrue();
                    assertThat(vex.hasCode("AMOUNT_WHITESPACE")).isTrue();
                    assertThat(vex.hasCode("PAYER_REFERENCE_FORMAT")).isTrue();
                    assertThat(vex.hasCode("CORRELATION_ID_FORMAT")).isTrue();
                });

        // Non-positive amount and above cap
        assertThatThrownBy(() -> validator.validate(new RawRepaymentCommand(
                TENANT_A.toString(), UUID.randomUUID().toString(), "idem-valid-001", "0.00",
                "AED", "BANK_TRANSFER", "PAYER-001", "owner", "corr-001", TODAY, 0L)))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> assertThat(((RepaymentInputValidationException) ex).hasCode("AMOUNT_NOT_POSITIVE")).isTrue());

        assertThatThrownBy(() -> validator.validate(new RawRepaymentCommand(
                TENANT_A.toString(), UUID.randomUUID().toString(), "idem-valid-002", "10000000.01",
                "AED", "BANK_TRANSFER", "PAYER-001", "owner", "corr-002", TODAY, 0L)))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> assertThat(((RepaymentInputValidationException) ex).hasCode("AMOUNT_EXCEEDS_POLICY_CAP")).isTrue());

        // Custom policy minimum check
        RepaymentValidationPolicy strictMinPolicy = new RepaymentValidationPolicy(
                new BigDecimal("10.00"), new BigDecimal("5000.00"), 2,
                Set.of("AED"), Set.of("BANK_TRANSFER"), Set.of("owner"), 1, 10, 8, 64
        );
        RepaymentInputValidator strictValidator = new RepaymentInputValidator(strictMinPolicy, FIXED_CLOCK);
        assertThatThrownBy(() -> strictValidator.validate(new RawRepaymentCommand(
                TENANT_A.toString(), UUID.randomUUID().toString(), "idem-valid-003", "5.00",
                "AED", "BANK_TRANSFER", "PAYER-001", "owner", "corr-003", TODAY, 0L)))
                .isInstanceOf(RepaymentInputValidationException.class)
                .satisfies(ex -> assertThat(((RepaymentInputValidationException) ex).hasCode("AMOUNT_BELOW_MINIMUM")).isTrue());

        // Policy constructor guards
        assertThatThrownBy(() -> new RepaymentValidationPolicy(
                BigDecimal.ZERO, new BigDecimal("100.00"), 2, Set.of("AED"), Set.of("CARD"), Set.of("owner"), 1, 1, 8, 64))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentValidationPolicy(
                new BigDecimal("200.00"), new BigDecimal("100.00"), 2, Set.of("AED"), Set.of("CARD"), Set.of("owner"), 1, 1, 8, 64))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 5, Set.of("AED"), Set.of("CARD"), Set.of("owner"), 1, 1, 8, 64))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, Set.of(), Set.of("CARD"), Set.of("owner"), 1, 1, 8, 64))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, Set.of("AED"), Set.of(), Set.of("owner"), 1, 1, 8, 64))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, Set.of("AED"), Set.of("CARD"), Set.of(), 1, 1, 8, 64))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, Set.of("AED"), Set.of("CARD"), Set.of("owner"), -1, 1, 8, 64))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, Set.of("AED"), Set.of("CARD"), Set.of("owner"), 1, 1, 10, 5))
                .isInstanceOf(IllegalArgumentException.class);

        // Violation & exception guards
        assertThatThrownBy(() -> new RepaymentValidationViolation(" ", "CODE", "msg"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentValidationViolation("field", " ", "msg"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentValidationViolation("field", "CODE", " "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RepaymentInputValidationException(List.of()))
                .isInstanceOf(IllegalArgumentException.class);

        // Custom policy service execution
        InMemoryRepaymentAuditStore store = new InMemoryRepaymentAuditStore();
        UUID loanId = UUID.randomUUID();
        store.seedLoan(new RepaymentAuditLedgerState(
                TENANT_A, loanId, "AED", new BigDecimal("1000.00"), new BigDecimal("1000.00"),
                new BigDecimal("50.00"), BigDecimal.ZERO.setScale(2), BigDecimal.ZERO.setScale(2),
                RepaymentLedgerStatus.ACTIVE, 0L, 0L, RepaymentAuditEntry.GENESIS_HASH,
                List.of(new RepaymentScheduleInstallment(
                        1, new BigDecimal("1000.00"), new BigDecimal("50.00"),
                        BigDecimal.ZERO.setScale(2), BigDecimal.ZERO.setScale(2)))
        ));
        RepaymentValidationGuardService customService =
                new RepaymentValidationGuardService(store, strictMinPolicy, FIXED_CLOCK);
        ValidatedRepaymentReceipt payoff = customService.validateAndApplyRepayment(new RawRepaymentCommand(
                TENANT_A.toString(), loanId.toString(), "idem-elms-202-payoff", "1050.00",
                "AED", "BANK_TRANSFER", "PAYER-PAYOFF-001", "owner", "corr-payoff-001", TODAY, 0L));
        assertThat(payoff.auditReceipt().loanStatusAfter()).isEqualTo(RepaymentLedgerStatus.PAID_OFF);
    }

    private static void insertValidatedCommand(
            Connection conn,
            UUID tenantId,
            UUID id,
            UUID loanId,
            String idempotencyKey,
            BigDecimal paymentAmount,
            String currency,
            String paymentChannel,
            String payerReference,
            String actorRole,
            String correlationId,
            LocalDate valueDate,
            long expectedVersion,
            String commandFingerprint
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO loan_repayment_validated_commands "
                        + "(tenant_id, id, loan_id, idempotency_key, payment_amount, currency, "
                        + "payment_channel, payer_reference, actor_role, correlation_id, "
                        + "value_date, expected_version, command_fingerprint) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setObject(1, tenantId);
            ps.setObject(2, id);
            ps.setObject(3, loanId);
            ps.setString(4, idempotencyKey);
            ps.setBigDecimal(5, paymentAmount);
            ps.setString(6, currency);
            ps.setString(7, paymentChannel);
            ps.setString(8, payerReference);
            ps.setString(9, actorRole);
            ps.setString(10, correlationId);
            ps.setDate(11, Date.valueOf(valueDate));
            ps.setLong(12, expectedVersion);
            ps.setString(13, commandFingerprint);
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

    private static Path resolveMigrationPath() {
        String rel = "lending-runtime/src/main/resources/db/migration/"
                + "V202__lend_repayment_reconciliation_input_validation_guards_rls.sql";
        for (Path base : List.of(Path.of("."), Path.of(".."), Path.of("../.."))) {
            Path candidate = base.resolve(rel).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        return Path.of(rel);
    }
}
