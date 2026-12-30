package com.loanmanagement.runtime.disbursement.validation;

import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditEntry;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditLedgerState;
import com.loanmanagement.runtime.disbursement.audit.InMemoryDisbursementAuditStore;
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
 * for V186__lend_disbursement_input_validation_guards_rls.sql plus edge-guard branch coverage.
 */
class LoanDisbursementInputValidationPostgresRlsAndEdgeTest {

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final String VALID_UAE_IBAN = "AE070331234567890123456";
    private static final String VALID_GB_IBAN = "GB82WEST12345698765432";
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-30T16:00:00Z"), ZoneOffset.UTC);
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 30);

    @Test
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
                    st.execute("CREATE ROLE elms186_rls_app NOLOGIN NOSUPERUSER NOBYPASSRLS");
                    st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON "
                            + "loan_disbursement_validated_commands, "
                            + "loan_disbursement_validation_rejections "
                            + "TO elms186_rls_app");
                }

                conn.setAutoCommit(false);
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms186_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_A + "', true)");
                }

                // 1. Valid command inserts cleanly
                insertValidatedCommand(conn, TENANT_A, cmdId, loanId, "idem-pg-186-001",
                        new BigDecimal("25000.00"), "AED", VALID_UAE_IBAN, "owner", "corr-pg-186-001",
                        TODAY, 0L, "a".repeat(64));

                // 2. Duplicate (tenant_id, idempotency_key) rejected by UNIQUE constraint
                var spDup = conn.setSavepoint("dup_idem");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-186-001", new BigDecimal("25000.00"), "AED", VALID_UAE_IBAN,
                        "owner", "corr-pg-186-002", TODAY, 0L, "b".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spDup);

                // 3. Defense-in-depth DB CHECK constraints reject malformed inputs
                var spBadKey = conn.setSavepoint("bad_idem_key");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "bad key; DROP", new BigDecimal("100.00"), "AED", VALID_UAE_IBAN,
                        "owner", "corr-pg-186-003", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadKey);

                var spBadCap = conn.setSavepoint("bad_cap");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-186-cap", new BigDecimal("10000000.01"), "AED", VALID_UAE_IBAN,
                        "owner", "corr-pg-186-004", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadCap);

                var spBadCcy = conn.setSavepoint("bad_ccy");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-186-ccy", new BigDecimal("100.00"), "BTC", VALID_UAE_IBAN,
                        "owner", "corr-pg-186-005", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadCcy);

                var spBadRole = conn.setSavepoint("bad_role");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-186-role", new BigDecimal("100.00"), "AED", VALID_UAE_IBAN,
                        "admin", "corr-pg-186-006", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadRole);

                var spBadIban = conn.setSavepoint("bad_iban");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-186-iban", new BigDecimal("100.00"), "AED", "invalid-iban",
                        "owner", "corr-pg-186-007", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spBadIban);

                // 4. Rejection audit log is append-only (UPDATE & DELETE rejected by trigger)
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO loan_disbursement_validation_rejections "
                                + "(tenant_id, id, loan_id, idempotency_key, violation_count, violation_codes, actor_role, correlation_id) "
                                + "VALUES (?::uuid, ?::uuid, ?::uuid, 'idem-bad-186', 2, 'IBAN_INVALID,AMOUNT_SCALE_EXCEEDED', 'owner', 'corr-rej-1')")) {
                    ps.setString(1, TENANT_A.toString());
                    ps.setString(2, rejectionId.toString());
                    ps.setString(3, loanId.toString());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }

                var spUpd = conn.setSavepoint("rej_update_forbidden");
                assertThatThrownBy(() -> {
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate("UPDATE loan_disbursement_validation_rejections SET violation_codes = 'TAMPERED'");
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spUpd);

                var spDel = conn.setSavepoint("rej_delete_forbidden");
                assertThatThrownBy(() -> {
                    try (Statement st = conn.createStatement()) {
                        st.executeUpdate("DELETE FROM loan_disbursement_validation_rejections");
                    }
                }).isInstanceOf(SQLException.class).hasMessageContaining("append-only");
                conn.rollback(spDel);

                assertThat(countRows(conn, "loan_disbursement_validated_commands")).isEqualTo(1);
                assertThat(countRows(conn, "loan_disbursement_validation_rejections")).isEqualTo(1);
                conn.commit();

                // 5. Tenant B sees 0 rows and cross-tenant write is rejected by FORCE RLS WITH CHECK
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms186_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '" + TENANT_B + "', true)");
                }
                assertThat(countRows(conn, "loan_disbursement_validated_commands")).isZero();
                assertThat(countRows(conn, "loan_disbursement_validation_rejections")).isZero();

                var spCross = conn.setSavepoint("cross_tenant_write");
                assertThatThrownBy(() -> insertValidatedCommand(conn, TENANT_A, UUID.randomUUID(), loanId,
                        "idem-pg-186-xtenant", new BigDecimal("500.00"), "AED", VALID_UAE_IBAN,
                        "owner", "corr-pg-186-xtenant", TODAY, 0L, "a".repeat(64)))
                        .isInstanceOf(SQLException.class);
                conn.rollback(spCross);
                conn.commit();

                // 6. Unset app.current_tenant fails closed with 0 visible rows
                try (Statement st = conn.createStatement()) {
                    st.execute("SET LOCAL ROLE elms186_rls_app");
                    st.execute("SELECT set_config('app.current_tenant', '', true)");
                }
                assertThat(countRows(conn, "loan_disbursement_validated_commands")).isZero();
                assertThat(countRows(conn, "loan_disbursement_validation_rejections")).isZero();
                conn.commit();
            }
        }
    }

    @Test
    void coversAllValidatorPolicyIbanAndExceptionEdgeBranches() {
        // ValidationViolation guards
        assertThatThrownBy(() -> new ValidationViolation(null, "CODE", "msg"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ValidationViolation(" ", "CODE", "msg"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ValidationViolation("field", null, "msg"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ValidationViolation("field", " ", "msg"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ValidationViolation("field", "CODE", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ValidationViolation("field", "CODE", " "))
                .isInstanceOf(IllegalArgumentException.class);

        // DisbursementInputValidationException empty/null guard
        assertThatThrownBy(() -> new DisbursementInputValidationException(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementInputValidationException(List.of()))
                .isInstanceOf(IllegalArgumentException.class);

        // Policy constructor guards
        Set<String> ccy = Set.of("AED", "GBP");
        Set<String> roles = Set.of("owner");
        assertThatThrownBy(() -> new DisbursementValidationPolicy(
                BigDecimal.ZERO, new BigDecimal("100.00"), 2, ccy, roles, 1, 30, 8, 128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementValidationPolicy(
                new BigDecimal("200.00"), new BigDecimal("100.00"), 2, ccy, roles, 1, 30, 8, 128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), -1, ccy, roles, 1, 30, 8, 128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 5, ccy, roles, 1, 30, 8, 128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, Set.of(), roles, 1, 30, 8, 128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, null, roles, 1, 30, 8, 128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, ccy, Set.of(), 1, 30, 8, 128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, ccy, null, 1, 30, 8, 128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, ccy, roles, -1, 30, 8, 128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, ccy, roles, 1, -1, 8, 128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, ccy, roles, 1, 30, 0, 128))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, ccy, roles, 1, 30, 20, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DisbursementValidationPolicy(
                new BigDecimal("1.00"), new BigDecimal("100.00"), 2, ccy, roles, 1, 30, 8, 129))
                .isInstanceOf(IllegalArgumentException.class);

        // IbanValidator edge cases
        assertThat(IbanValidator.isValidIban(null)).isFalse();
        assertThat(IbanValidator.isValidIban("AE070331234")).isFalse(); // too short
        assertThat(IbanValidator.isValidIban("AE07" + "1".repeat(32))).isFalse(); // too long
        assertThat(IbanValidator.isValidIban("ae070331234567890123456")).isFalse(); // lowercase
        assertThat(IbanValidator.isValidIban("AE07033123456789012345")).isFalse(); // UAE wrong length (22)
        assertThat(IbanValidator.isValidIban("AE07ABC1234567890123456")).isFalse(); // UAE non-numeric BBAN
        assertThat(IbanValidator.isValidIban(VALID_UAE_IBAN)).isTrue();
        assertThat(IbanValidator.isValidIban(VALID_GB_IBAN)).isTrue(); // non-AE alphanumeric BBAN

        // Custom policy with higher minimum to cover AMOUNT_BELOW_MINIMUM
        DisbursementValidationPolicy customPolicy = new DisbursementValidationPolicy(
                new BigDecimal("50.00"),
                new BigDecimal("50000.00"),
                2,
                Set.of("AED", "GBP"),
                Set.of("owner", "treasury-officer"),
                1,
                30,
                8,
                32
        );
        DisbursementInputValidator validator = new DisbursementInputValidator(customPolicy, FIXED_CLOCK);

        // Null command
        assertThatThrownBy(() -> validator.validate(null))
                .isInstanceOf(DisbursementInputValidationException.class)
                .satisfies(ex -> assertThat(((DisbursementInputValidationException) ex).hasCode("COMMAND_NULL")).isTrue());

        // All missing / null fields
        assertThatThrownBy(() -> validator.validate(new RawDisbursementCommand(
                null, " ", null, null, null, null, null, null, null, null)))
                .isInstanceOf(DisbursementInputValidationException.class)
                .satisfies(ex -> {
                    DisbursementInputValidationException vex = (DisbursementInputValidationException) ex;
                    assertThat(vex.hasCode("TENANT_ID_MISSING")).isTrue();
                    assertThat(vex.hasCode("LOAN_ID_MISSING")).isTrue();
                    assertThat(vex.hasCode("IDEMPOTENCY_KEY_MISSING")).isTrue();
                    assertThat(vex.hasCode("AMOUNT_MISSING")).isTrue();
                    assertThat(vex.hasCode("CURRENCY_MISSING")).isTrue();
                    assertThat(vex.hasCode("IBAN_MISSING")).isTrue();
                    assertThat(vex.hasCode("ACTOR_ROLE_MISSING")).isTrue();
                    assertThat(vex.hasCode("CORRELATION_ID_MISSING")).isTrue();
                    assertThat(vex.hasCode("VALUE_DATE_MISSING")).isTrue();
                    assertThat(vex.hasCode("EXPECTED_VERSION_MISSING")).isTrue();
                });

        // Remaining format / length / whitespace / min branches
        UUID loanId = UUID.randomUUID();
        assertThatThrownBy(() -> validator.validate(new RawDisbursementCommand(
                "zzzzzzzz-zzzz-zzzz-zzzz-zzzzzzzzzzzz", // 36 chars invalid hex -> catch(IllegalArgumentException)
                " " + loanId + " ",                      // whitespace-padded UUID
                "short",                                 // < minIdempotencyKeyLength
                " 100.00 ",                              // amount whitespace
                "AED",
                VALID_UAE_IBAN,
                "OWNER_BAD",                             // invalid role format
                "c 1 ",                                  // correlation whitespace
                TODAY,
                0L)))
                .isInstanceOf(DisbursementInputValidationException.class)
                .satisfies(ex -> {
                    DisbursementInputValidationException vex = (DisbursementInputValidationException) ex;
                    assertThat(vex.hasCode("TENANT_ID_INVALID_UUID")).isTrue();
                    assertThat(vex.hasCode("LOAN_ID_INVALID_UUID")).isTrue();
                    assertThat(vex.hasCode("IDEMPOTENCY_KEY_LENGTH")).isTrue();
                    assertThat(vex.hasCode("AMOUNT_WHITESPACE")).isTrue();
                    assertThat(vex.hasCode("ACTOR_ROLE_FORMAT")).isTrue();
                    assertThat(vex.hasCode("CORRELATION_ID_WHITESPACE")).isTrue();
                });

        assertThatThrownBy(() -> validator.validate(new RawDisbursementCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem$bad*chars!",                      // disallowed chars
                "10.00",                                 // below minimum 50.00
                "AED",
                VALID_UAE_IBAN,
                "owner",
                "ab",                                    // correlation too short
                TODAY,
                0L)))
                .isInstanceOf(DisbursementInputValidationException.class)
                .satisfies(ex -> {
                    DisbursementInputValidationException vex = (DisbursementInputValidationException) ex;
                    assertThat(vex.hasCode("IDEMPOTENCY_KEY_FORMAT")).isTrue();
                    assertThat(vex.hasCode("AMOUNT_BELOW_MINIMUM")).isTrue();
                    assertThat(vex.hasCode("CORRELATION_ID_LENGTH")).isTrue();
                });

        assertThatThrownBy(() -> validator.validate(new RawDisbursementCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-" + "x".repeat(40),               // exceeds maxIdempotencyKeyLength 32
                "-50.00",                                // negative amount
                "AED",
                VALID_UAE_IBAN,
                "owner",
                "corr$bad!char",                         // disallowed chars in correlationId
                TODAY,
                0L)))
                .isInstanceOf(DisbursementInputValidationException.class)
                .satisfies(ex -> {
                    DisbursementInputValidationException vex = (DisbursementInputValidationException) ex;
                    assertThat(vex.hasCode("IDEMPOTENCY_KEY_LENGTH")).isTrue();
                    assertThat(vex.hasCode("AMOUNT_NOT_POSITIVE")).isTrue();
                    assertThat(vex.hasCode("CORRELATION_ID_FORMAT")).isTrue();
                });

        assertThatThrownBy(() -> validator.validate(new RawDisbursementCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-valid-length",
                "100.00",
                "AED",
                VALID_UAE_IBAN,
                "owner",
                "c".repeat(129),                        // correlation too long (> 128)
                TODAY,
                0L)))
                .isInstanceOf(DisbursementInputValidationException.class)
                .satisfies(ex -> assertThat(((DisbursementInputValidationException) ex).hasCode("CORRELATION_ID_LENGTH")).isTrue());

        // Valid GBP command with custom policy via DisbursementValidationGuardService(store, customPolicy, clock)
        InMemoryDisbursementAuditStore store = new InMemoryDisbursementAuditStore();
        store.seedLoan(new DisbursementAuditLedgerState(
                TENANT_A, loanId, new BigDecimal("250.00"), "GBP", false, 0L, 0L, DisbursementAuditEntry.GENESIS_HASH));
        DisbursementValidationGuardService guardService =
                new DisbursementValidationGuardService(store, customPolicy, FIXED_CLOCK);
        ValidatedDisbursementReceipt gbpReceipt = guardService.validateAndDisburse(new RawDisbursementCommand(
                TENANT_A.toString(),
                loanId.toString(),
                "idem-gbp-valid-01",
                "250",
                "GBP",
                VALID_GB_IBAN,
                "treasury-officer",
                "corr-gbp-01",
                TODAY.minusDays(1),
                0L
        ));
        assertThat(gbpReceipt.replayed()).isFalse();
        assertThat(gbpReceipt.auditReceipt().principalAmount()).isEqualByComparingTo("250.00");
        assertThat(gbpReceipt.beneficiaryIban()).isEqualTo(VALID_GB_IBAN);
    }

    private static void insertValidatedCommand(
            Connection conn,
            UUID tenantId,
            UUID id,
            UUID loanId,
            String idempotencyKey,
            BigDecimal principalAmount,
            String currency,
            String beneficiaryIban,
            String actorRole,
            String correlationId,
            LocalDate valueDate,
            long expectedVersion,
            String fingerprint
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO loan_disbursement_validated_commands "
                        + "(tenant_id, id, loan_id, idempotency_key, principal_amount, currency, "
                        + "beneficiary_iban, actor_role, correlation_id, requested_value_date, expected_version, command_fingerprint) "
                        + "VALUES (?::uuid, ?::uuid, ?::uuid, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, tenantId.toString());
            ps.setString(2, id.toString());
            ps.setString(3, loanId.toString());
            ps.setString(4, idempotencyKey);
            ps.setBigDecimal(5, principalAmount);
            ps.setString(6, currency);
            ps.setString(7, beneficiaryIban);
            ps.setString(8, actorRole);
            ps.setString(9, correlationId);
            ps.setDate(10, Date.valueOf(valueDate));
            ps.setLong(11, expectedVersion);
            ps.setString(12, fingerprint);
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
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
                Path.of("lending-runtime/src/main/resources/db/migration/V186__lend_disbursement_input_validation_guards_rls.sql"),
                Path.of("src/main/resources/db/migration/V186__lend_disbursement_input_validation_guards_rls.sql"))) {
            if (Files.exists(candidate)) {
                return candidate;
            }
        }
        throw new IOException("Unable to locate V186__lend_disbursement_input_validation_guards_rls.sql");
    }
}
