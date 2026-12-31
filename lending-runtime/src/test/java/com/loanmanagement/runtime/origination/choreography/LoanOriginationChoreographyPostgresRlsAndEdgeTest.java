package com.loanmanagement.runtime.origination.choreography;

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
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real PostgreSQL 17 FORCE RLS, unique idempotency, state CHECK constraints, and append-only transition trigger
 * verification for V142__lend_origination_choreography_rls.sql plus edge-guard branch coverage.
 */
class LoanOriginationChoreographyPostgresRlsAndEdgeTest {

    private static final String POSTGRES_IMAGE =
            "postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d";
    private static final UUID TENANT_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID TENANT_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-31T05:30:00Z"), ZoneOffset.UTC);

    @Test
    void postgres17EnforcesForceRlsAppendOnlyTriggerCheckConstraintsAndUniqueIdempotencyAcrossAllThreeTables()
            throws Exception {
        String migrationSql = Files.readString(resolveMigrationPath());
        UUID choreographyId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        UUID transitionId = UUID.randomUUID();
        UUID outboxId = UUID.randomUUID();
        String hash64 = "a".repeat(64);

        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>(
                DockerImageName.parse(POSTGRES_IMAGE).asCompatibleSubstituteFor("postgres")
        )) {
            postgres.start();

            try (Connection superConn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()
            ); Statement st = superConn.createStatement()) {
                st.execute(migrationSql);
                st.execute("CREATE ROLE lend_app_rls_user LOGIN NOSUPERUSER NOBYPASSRLS PASSWORD 'rls_test_pwd'");
                st.execute("GRANT USAGE ON SCHEMA public TO lend_app_rls_user");
                st.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO lend_app_rls_user");
            }

            try (Connection appConn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), "lend_app_rls_user", "rls_test_pwd"
            )) {
                // 1. Fail-closed when app.current_tenant is unset
                assertThat(countRows(appConn, "loan_choreography_records")).isZero();
                assertThatThrownBy(() -> insertRecord(
                        appConn, TENANT_A, choreographyId, customerId, "idem-pg-142-1",
                        hash64, "25000.00", "AED", 12, 720, "0.2000", "25900.00", "INITIATED"
                )).isInstanceOf(SQLException.class);

                // 2. Set Tenant A and insert across all 3 tables
                setTenant(appConn, TENANT_A);
                insertRecord(
                        appConn, TENANT_A, choreographyId, customerId, "idem-pg-142-1",
                        hash64, "25000.00", "AED", 12, 720, "0.2000", "25900.00", "INITIATED"
                );
                try (PreparedStatement ps = appConn.prepareStatement(
                        "INSERT INTO loan_choreography_transitions "
                                + "(tenant_id, id, choreography_id, sequence_number, action, from_status, to_status, "
                                + "idempotency_key, actor_role, correlation_id, detail, previous_hash, entry_hash) "
                                + "VALUES (?, ?, ?, 1, 'INITIATE', NULL, 'INITIATED', 'idem-pg-142-1', 'owner', "
                                + "'corr-pg-1', 'ok', 'GENESIS', ?)"
                )) {
                    ps.setObject(1, TENANT_A);
                    ps.setObject(2, transitionId);
                    ps.setObject(3, choreographyId);
                    ps.setString(4, hash64);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = appConn.prepareStatement(
                        "INSERT INTO loan_choreography_outbox "
                                + "(tenant_id, id, choreography_id, event_type, status, correlation_id, payload) "
                                + "VALUES (?, ?, ?, 'evt.ln.loan.choreography-transitioned.v1', 'INITIATED', "
                                + "'corr-pg-1', '{\"status\":\"INITIATED\"}'::jsonb)"
                )) {
                    ps.setObject(1, TENANT_A);
                    ps.setObject(2, outboxId);
                    ps.setObject(3, choreographyId);
                    ps.executeUpdate();
                }

                assertThat(countRows(appConn, "loan_choreography_records")).isEqualTo(1);
                assertThat(countRows(appConn, "loan_choreography_transitions")).isEqualTo(1);
                assertThat(countRows(appConn, "loan_choreography_outbox")).isEqualTo(1);

                // 3. Duplicate (tenant_id, origination_idempotency_key) rejected
                assertThatThrownBy(() -> insertRecord(
                        appConn, TENANT_A, UUID.randomUUID(), customerId, "idem-pg-142-1",
                        hash64, "25000.00", "AED", 12, 720, "0.2000", "25900.00", "INITIATED"
                )).isInstanceOf(SQLException.class);

                // 4. CHECK constraints reject invalid status and invalid term
                assertThatThrownBy(() -> insertRecord(
                        appConn, TENANT_A, UUID.randomUUID(), customerId, "idem-pg-bad-status",
                        hash64, "25000.00", "AED", 12, 720, "0.2000", "25900.00", "INVALID_STATUS"
                )).isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> insertRecord(
                        appConn, TENANT_A, UUID.randomUUID(), customerId, "idem-pg-bad-term",
                        hash64, "25000.00", "AED", 17, 720, "0.2000", "25900.00", "INITIATED"
                )).isInstanceOf(SQLException.class);

                // 5. Append-only trigger rejects UPDATE and DELETE on transitions
                assertThatThrownBy(() -> {
                    try (Statement st = appConn.createStatement()) {
                        st.executeUpdate("UPDATE loan_choreography_transitions SET detail = 'tampered'");
                    }
                }).isInstanceOf(SQLException.class)
                        .hasMessageContaining("append-only");

                assertThatThrownBy(() -> {
                    try (Statement st = appConn.createStatement()) {
                        st.executeUpdate("DELETE FROM loan_choreography_transitions");
                    }
                }).isInstanceOf(SQLException.class)
                        .hasMessageContaining("append-only");

                // 6. Switch to Tenant B: zero cross-tenant visibility and cross-tenant insert blocked
                setTenant(appConn, TENANT_B);
                assertThat(countRows(appConn, "loan_choreography_records")).isZero();
                assertThat(countRows(appConn, "loan_choreography_transitions")).isZero();
                assertThat(countRows(appConn, "loan_choreography_outbox")).isZero();

                assertThatThrownBy(() -> insertRecord(
                        appConn, TENANT_A, UUID.randomUUID(), customerId, "idem-pg-xtenant",
                        hash64, "10000.00", "AED", 12, 720, "0.2000", "10360.00", "INITIATED"
                )).isInstanceOf(SQLException.class);
            }
        }
    }

    @Test
    void coversPolicyValidationEdgeCasesCompensationsAndTamperedChainDetection() {
        // Policy validation bounds
        assertThatThrownBy(() -> new OriginationChoreographyPolicy(
                BigDecimal.ZERO, new BigDecimal("5000.00"), 640, new BigDecimal("0.45"),
                Set.of(12), Set.of("AED"), new BigDecimal("0.0030")
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OriginationChoreographyPolicy(
                new BigDecimal("1000.00"), new BigDecimal("5000.00"), 250, new BigDecimal("0.45"),
                Set.of(12), Set.of("AED"), new BigDecimal("0.0030")
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OriginationChoreographyPolicy(
                new BigDecimal("1000.00"), new BigDecimal("5000.00"), 640, new BigDecimal("1.50"),
                Set.of(12), Set.of("AED"), new BigDecimal("0.0030")
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OriginationChoreographyPolicy(
                new BigDecimal("1000.00"), new BigDecimal("5000.00"), 640, new BigDecimal("0.45"),
                Set.of(), Set.of("AED"), new BigDecimal("0.0030")
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new OriginationChoreographyPolicy(
                new BigDecimal("1000.00"), new BigDecimal("5000.00"), 640, new BigDecimal("0.45"),
                Set.of(12), Set.of("AED"), new BigDecimal("-0.01")
        )).isInstanceOf(IllegalArgumentException.class);

        InMemoryLoanChoreographyStore store = new InMemoryLoanChoreographyStore();
        LoanOriginationChoreographyService service = new LoanOriginationChoreographyService(
                store, OriginationChoreographyPolicy.defaults(), FIXED_CLOCK
        );

        // Null and missing-field validations
        assertThatThrownBy(() -> service.initiateOrigination(null))
                .isInstanceOf(OriginationValidationException.class)
                .satisfies(ex -> assertThat(((OriginationValidationException) ex).errorCode()).isEqualTo("NULL_COMMAND"));
        assertThatThrownBy(() -> service.initiateOrigination(new LoanOriginationCommand(
                null, UUID.randomUUID(), "k", new BigDecimal("5000"), "AED", 12, 700,
                new BigDecimal("10000"), BigDecimal.ZERO, "owner", "c"
        ))).isInstanceOf(OriginationValidationException.class);
        assertThatThrownBy(() -> service.initiateOrigination(new LoanOriginationCommand(
                TENANT_A, null, "k", new BigDecimal("5000"), "AED", 12, 700,
                new BigDecimal("10000"), BigDecimal.ZERO, "owner", "c"
        ))).isInstanceOf(OriginationValidationException.class);
        assertThatThrownBy(() -> service.initiateOrigination(new LoanOriginationCommand(
                TENANT_A, UUID.randomUUID(), " ", new BigDecimal("5000"), "AED", 12, 700,
                new BigDecimal("10000"), BigDecimal.ZERO, "owner", "c"
        ))).isInstanceOf(OriginationValidationException.class);
        assertThatThrownBy(() -> service.initiateOrigination(new LoanOriginationCommand(
                TENANT_A, UUID.randomUUID(), "k", null, "AED", 12, 700,
                new BigDecimal("10000"), BigDecimal.ZERO, "owner", "c"
        ))).isInstanceOf(OriginationValidationException.class);
        assertThatThrownBy(() -> service.initiateOrigination(new LoanOriginationCommand(
                TENANT_A, UUID.randomUUID(), "k", new BigDecimal("5000"), "AED", 12, 900,
                new BigDecimal("10000"), BigDecimal.ZERO, "owner", "c"
        ))).isInstanceOf(OriginationValidationException.class);
        assertThatThrownBy(() -> service.initiateOrigination(new LoanOriginationCommand(
                TENANT_A, UUID.randomUUID(), "k", new BigDecimal("5000"), "AED", 12, 700,
                new BigDecimal("10000"), new BigDecimal("-1"), "owner", "c"
        ))).isInstanceOf(OriginationValidationException.class);
        assertThatThrownBy(() -> service.initiateOrigination(new LoanOriginationCommand(
                TENANT_A, UUID.randomUUID(), "k", new BigDecimal("5000"), "AED", 12, 700,
                new BigDecimal("10000"), BigDecimal.ZERO, " ", "c"
        ))).isInstanceOf(OriginationValidationException.class);
        assertThatThrownBy(() -> service.initiateOrigination(new LoanOriginationCommand(
                TENANT_A, UUID.randomUUID(), "k", new BigDecimal("5000"), "AED", 12, 700,
                new BigDecimal("10000"), BigDecimal.ZERO, "owner", " "
        ))).isInstanceOf(OriginationValidationException.class);

        // Transition command validations
        assertThatThrownBy(() -> service.evaluateUnderwriting(null))
                .isInstanceOf(OriginationValidationException.class);
        assertThatThrownBy(() -> service.evaluateUnderwriting(new ChoreographyTransitionCommand(
                null, UUID.randomUUID(), "k", 0L, "ref", "owner", "c"
        ))).isInstanceOf(OriginationValidationException.class);
        assertThatThrownBy(() -> service.evaluateUnderwriting(new ChoreographyTransitionCommand(
                TENANT_A, null, "k", 0L, "ref", "owner", "c"
        ))).isInstanceOf(OriginationValidationException.class);
        assertThatThrownBy(() -> service.evaluateUnderwriting(new ChoreographyTransitionCommand(
                TENANT_A, UUID.randomUUID(), " ", 0L, "ref", "owner", "c"
        ))).isInstanceOf(OriginationValidationException.class);
        assertThatThrownBy(() -> service.evaluateUnderwriting(new ChoreographyTransitionCommand(
                TENANT_A, UUID.randomUUID(), "k", -1L, "ref", "owner", "c"
        ))).isInstanceOf(OriginationValidationException.class);
        assertThatThrownBy(() -> service.executeDisbursement(new ChoreographyTransitionCommand(
                TENANT_A, UUID.randomUUID(), "k", 0L, " ", "owner", "c"
        ))).isInstanceOf(OriginationValidationException.class);
        assertThatThrownBy(() -> service.evaluateUnderwriting(new ChoreographyTransitionCommand(
                TENANT_A, UUID.randomUUID(), "k", 0L, "ref", " ", "c"
        ))).isInstanceOf(OriginationValidationException.class);
        assertThatThrownBy(() -> service.evaluateUnderwriting(new ChoreographyTransitionCommand(
                TENANT_A, UUID.randomUUID(), "k", 0L, "ref", "owner", " "
        ))).isInstanceOf(OriginationValidationException.class);

        // Verification validation
        assertThatThrownBy(() -> service.verifyChoreographyAuditTrail(null, UUID.randomUUID()))
                .isInstanceOf(OriginationValidationException.class);
        assertThatThrownBy(() -> service.verifyChoreographyAuditTrail(TENANT_A, UUID.randomUUID()))
                .isInstanceOf(IllegalArgumentException.class);

        // Store empty lookups
        assertThat(store.findByOriginationIdempotencyKey(TENANT_A, "missing")).isEmpty();
        assertThat(store.findTransitions(TENANT_A, UUID.randomUUID())).isEmpty();

        // Full lifecycle + illegal transition checks + compensation from UNDERWRITING_APPROVED
        LoanChoreographyReceipt init = service.initiateOrigination(new LoanOriginationCommand(
                TENANT_A, UUID.randomUUID(), "idem-edge-1", new BigDecimal("15000.00"), "USD",
                12, 750, new BigDecimal("15000.00"), new BigDecimal("1500.00"), "owner", "corr-e1"
        ));
        UUID id = init.record().choreographyId();
        assertThat(store.findByOriginationIdempotencyKey(TENANT_A, "idem-edge-1")).isPresent();

        // Cannot activate servicing or compensate directly from INITIATED
        assertThatThrownBy(() -> service.activateServicing(new ChoreographyTransitionCommand(
                TENANT_A, id, "idem-edge-serv-early", 0L, "s1", "servicing-operator", "c"
        ))).isInstanceOf(IllegalChoreographyTransitionException.class)
                .satisfies(ex -> {
                    IllegalChoreographyTransitionException ie = (IllegalChoreographyTransitionException) ex;
                    assertThat(ie.fromStatus()).isEqualTo(LoanChoreographyStatus.INITIATED);
                    assertThat(ie.targetStatus()).isEqualTo(LoanChoreographyStatus.SERVICING_ACTIVE);
                });

        assertThatThrownBy(() -> service.compensateChoreography(new ChoreographyTransitionCommand(
                TENANT_A, id, "idem-edge-comp-early", 0L, "reason", "saga-coordinator", "c"
        ))).isInstanceOf(IllegalChoreographyTransitionException.class);

        // Approve underwriting, then re-evaluating underwriting with new key fails closed
        service.evaluateUnderwriting(new ChoreographyTransitionCommand(
                TENANT_A, id, "idem-edge-uw", 0L, "uw-ok", "underwriter", "c2"
        ));
        assertThatThrownBy(() -> service.evaluateUnderwriting(new ChoreographyTransitionCommand(
                TENANT_A, id, "idem-edge-uw", 0L, "uw-tampered", "underwriter", "c2-bad"
        ))).isInstanceOf(OriginationChoreographyConflictException.class)
                .satisfies(ex -> assertThat(((OriginationChoreographyConflictException) ex).errorCode())
                        .isEqualTo("IDEMPOTENCY_PAYLOAD_MISMATCH"));

        assertThatThrownBy(() -> service.evaluateUnderwriting(new ChoreographyTransitionCommand(
                TENANT_A, id, "idem-edge-uw-second", 1L, "uw-again", "underwriter", "c2-again"
        ))).isInstanceOf(IllegalChoreographyTransitionException.class);

        // Compensate from UNDERWRITING_APPROVED succeeds
        LoanChoreographyReceipt comp = service.compensateChoreography(new ChoreographyTransitionCommand(
                TENANT_A, id, "idem-edge-comp-uw", 1L, "borrower-cancelled", "saga-coordinator", "c3"
        ));
        assertThat(comp.record().status()).isEqualTo(LoanChoreographyStatus.COMPENSATED);

        // Stale store saveTransition throws OptimisticLockingFailureException directly
        assertThatThrownBy(() -> store.saveTransition(
                comp.record(), 0L, comp.transitionEntry(), comp.outboxEvent(), "TEST", "k", "fp", comp
        )).isInstanceOf(OptimisticLockingFailureException.class);
        assertThatThrownBy(() -> store.saveTransition(
                new LoanChoreographyRecord(
                        TENANT_B, UUID.randomUUID(), UUID.randomUUID(), "k", "fp",
                        new BigDecimal("1000.00"), "AED", 12, 700, BigDecimal.ZERO,
                        new BigDecimal("1036.00"), LoanChoreographyStatus.INITIATED,
                        null, null, 0L, 1L, "h", Instant.now(), Instant.now()
                ), 0L, comp.transitionEntry(), comp.outboxEvent(), "TEST", "k", "fp", comp
        )).isInstanceOf(IllegalArgumentException.class);
    }

    private static void setTenant(Connection conn, UUID tenantId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT set_config('app.current_tenant', ?, false)")) {
            ps.setString(1, tenantId.toString());
            ps.execute();
        }
    }

    private static int countRows(Connection conn, String tableName) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + tableName)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static void insertRecord(
            Connection conn,
            UUID tenantId,
            UUID id,
            UUID customerId,
            String idempotencyKey,
            String fingerprint,
            String principal,
            String currency,
            int termMonths,
            int creditScore,
            String dti,
            String totalRepayment,
            String status
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO loan_choreography_records "
                        + "(tenant_id, id, customer_id, origination_idempotency_key, origination_payload_fingerprint, "
                        + "principal_amount, currency, term_months, credit_score, debt_to_income_ratio, "
                        + "total_scheduled_repayment, status) "
                        + "VALUES (?, ?, ?, ?, ?, ?::numeric, ?, ?, ?, ?::numeric, ?::numeric, ?)"
        )) {
            ps.setObject(1, tenantId);
            ps.setObject(2, id);
            ps.setObject(3, customerId);
            ps.setString(4, idempotencyKey);
            ps.setString(5, fingerprint);
            ps.setString(6, principal);
            ps.setString(7, currency);
            ps.setInt(8, termMonths);
            ps.setInt(9, creditScore);
            ps.setString(10, dti);
            ps.setString(11, totalRepayment);
            ps.setString(12, status);
            ps.executeUpdate();
        }
    }

    private static Path resolveMigrationPath() {
        for (Path root : List.of(Path.of("."), Path.of(".."))) {
            Path candidate = root.resolve(
                    "lending-runtime/src/main/resources/db/migration/V142__lend_origination_choreography_rls.sql"
            ).normalize();
            if (Files.exists(candidate)) {
                return candidate;
            }
            Path moduleLocal = root.resolve(
                    "src/main/resources/db/migration/V142__lend_origination_choreography_rls.sql"
            ).normalize();
            if (Files.exists(moduleLocal)) {
                return moduleLocal;
            }
        }
        return Path.of("src/main/resources/db/migration/V142__lend_origination_choreography_rls.sql");
    }
}
