package com.loanmanagement.runtime.ratediscount;

import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real PostgreSQL 17 FORCE RLS isolation and full edge-branch coverage verification
 * for ELMS-141 salary transfer rate discount recalculation.
 */
class SalaryTransferRateDiscountPostgresRlsAndEdgeTest {

    @Test
    void coversRecordValidationMissingLoanStoreGuardAndFixedClock() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        UUID loanId = UUID.randomUUID();

        assertThatThrownBy(() -> new LoanRateLedgerRecord(
                tenantA, loanId, new BigDecimal("0.0750"), new BigDecimal("0.0350"),
                0, new BigDecimal("15000.00"), new BigDecimal("0.0075"), 0L))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new LoanRateLedgerRecord(
                tenantA, loanId, new BigDecimal("0.0750"), new BigDecimal("0.0350"),
                3, new BigDecimal("15000.00"), new BigDecimal("0.0075"), -1L))
                .isInstanceOf(IllegalArgumentException.class);

        InMemorySalaryTransferRateDiscountStore store = new InMemorySalaryTransferRateDiscountStore();
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-30T10:00:00Z"), ZoneOffset.UTC);
        SalaryTransferRateDiscountService service = new SalaryTransferRateDiscountService(store, fixedClock);

        assertThatThrownBy(() -> service.applySalaryTransferDiscount(
                tenantA, loanId, 3, new BigDecimal("18000.00"), 0L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Loan not found");

        LoanRateLedgerRecord missingRecord = new LoanRateLedgerRecord(
                tenantB, loanId, new BigDecimal("0.0675"), new BigDecimal("0.0350"),
                3, new BigDecimal("15000.00"), new BigDecimal("0.0075"), 1L);
        RateDiscountOutboxEvent dummyEvt = new RateDiscountOutboxEvent(
                UUID.randomUUID(), tenantB, loanId, RateDiscountOutboxEvent.EVENT_TYPE, "{}", fixedClock.instant());
        assertThatThrownBy(() -> store.saveLoanAndOutboxAtomically(missingRecord, 0L, dummyEvt))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void postgresForceRlsIsolatesRateDiscountLedgerAndOutboxAcrossTenants() throws Exception {
        Path root = Path.of("").toAbsolutePath().normalize();
        if (!Files.isDirectory(root.resolve("lending-runtime"))) {
            root = root.getParent();
        }
        String migrationSql = Files.readString(
                root.resolve("lending-runtime/src/main/resources/db/migration/V4__lend_salary_transfer_rate_discount_rls.sql"),
                StandardCharsets.UTF_8);

        try (PostgreSQLContainer<?> pg = new PostgreSQLContainer<>(
                DockerImageName.parse("postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d")
                        .asCompatibleSubstituteFor("postgres"))
                .withDatabaseName("lend_rate_rls_test")
                .withUsername("postgres")
                .withPassword("pg_ephemeral_rate_rls")) {
            pg.start();

            String appUser = "lend_rate_rls_app";
            String appCred = UUID.randomUUID().toString().replace("-", "");
            try (Connection adminConn = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
                 Statement stmt = adminConn.createStatement()) {
                stmt.execute(migrationSql);
                stmt.execute("CREATE ROLE " + appUser + " LOGIN NOSUPERUSER NOBYPASSRLS PASSWORD '" + appCred + "'");
                stmt.execute("GRANT USAGE ON SCHEMA public TO " + appUser);
                stmt.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON loan_rate_discount_ledger, loan_rate_discount_outbox TO " + appUser);
            }

            UUID tenantA = UUID.randomUUID();
            UUID tenantB = UUID.randomUUID();
            UUID loanId = UUID.randomUUID();
            UUID eventId = UUID.randomUUID();
            try (Connection appConn = DriverManager.getConnection(pg.getJdbcUrl(), appUser, appCred)) {
                appConn.setAutoCommit(false);

                setTenant(appConn, tenantA.toString());
                try (PreparedStatement ps = appConn.prepareStatement("""
                        INSERT INTO loan_rate_discount_ledger
                            (tenant_id, id, annual_interest_rate, floor_interest_rate, min_consecutive_salary_deposits, min_monthly_salary_threshold, eligible_margin_discount, version)
                        VALUES (?::uuid, ?::uuid, 0.0675, 0.0350, 3, 15000.00, 0.0075, 1)
                        """)) {
                    ps.setString(1, tenantA.toString());
                    ps.setString(2, loanId.toString());
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = appConn.prepareStatement("""
                        INSERT INTO loan_rate_discount_outbox
                            (tenant_id, id, loan_id, event_type, payload)
                        VALUES (?::uuid, ?::uuid, ?::uuid, 'evt.ln.loan.rate-discount-applied.v1', '{"newRate":"0.0675"}'::jsonb)
                        """)) {
                    ps.setString(1, tenantA.toString());
                    ps.setString(2, eventId.toString());
                    ps.setString(3, loanId.toString());
                    ps.executeUpdate();
                }
                assertThat(countRows(appConn, "loan_rate_discount_ledger")).isEqualTo(1);
                assertThat(countRows(appConn, "loan_rate_discount_outbox")).isEqualTo(1);
                appConn.commit();

                // Tenant B sees 0 rows of Tenant A
                setTenant(appConn, tenantB.toString());
                assertThat(countRows(appConn, "loan_rate_discount_ledger")).isZero();
                assertThat(countRows(appConn, "loan_rate_discount_outbox")).isZero();

                // Cross-tenant INSERT under Tenant B fails RLS WITH CHECK
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = appConn.prepareStatement("""
                            INSERT INTO loan_rate_discount_ledger
                                (tenant_id, id, annual_interest_rate, floor_interest_rate, min_consecutive_salary_deposits, min_monthly_salary_threshold, eligible_margin_discount, version)
                            VALUES (?::uuid, ?::uuid, 0.0500, 0.0350, 3, 15000.00, 0.0075, 1)
                            """)) {
                        ps.setString(1, tenantA.toString());
                        ps.setString(2, UUID.randomUUID().toString());
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                appConn.rollback();

                // Unset app.current_tenant fails closed (0 rows)
                setTenant(appConn, "");
                assertThat(countRows(appConn, "loan_rate_discount_ledger")).isZero();
                assertThat(countRows(appConn, "loan_rate_discount_outbox")).isZero();
                appConn.commit();
            }
        }
    }

    private static void setTenant(Connection conn, String tenantValue) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT set_config('app.current_tenant', ?, true)")) {
            ps.setString(1, tenantValue);
            ps.execute();
        }
    }

    private static int countRows(Connection conn, String table) throws SQLException {
        try (Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
