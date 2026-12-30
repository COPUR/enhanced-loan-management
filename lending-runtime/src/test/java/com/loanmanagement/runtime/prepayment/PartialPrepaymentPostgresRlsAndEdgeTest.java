package com.loanmanagement.runtime.prepayment;

import jakarta.persistence.OptimisticLockException;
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
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real PostgreSQL 17 FORCE RLS isolation and full edge-branch coverage verification
 * for ELMS-139 partial loan prepayment & re-amortization.
 */
class PartialPrepaymentPostgresRlsAndEdgeTest {

    @Test
    void coversServiceAndStoreValidationMissingLoanAndConcurrencyGuards() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        InMemoryLoanPrepaymentStore store = new InMemoryLoanPrepaymentStore();
        PartialPrepaymentService service = new PartialPrepaymentService(store);

        assertThatThrownBy(() -> service.applyPartialPrepayment(
                tenantA, "LN-MISSING", new BigDecimal("100.00"), 1L, "idem-missing"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Loan not found");

        assertThatThrownBy(() -> PartialPrepaymentService.reamortize(
                new BigDecimal("1000.00"), new BigDecimal("0.10"), 0, LocalDate.of(2027, 1, 1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("positive");

        LoanScheduleRecord seeded = store.seedLoan(
                tenantA, "LN-STORE-GUARD", new BigDecimal("5000.00"), new BigDecimal("0.1200"), 5, LocalDate.of(2027, 3, 1));
        PrepaymentOutboxEvent dummyEvt = new PrepaymentOutboxEvent(
                UUID.randomUUID(), tenantA, "LN-STORE-GUARD",
                PartialPrepaymentService.EVENT_SCHEDULE_REAMORTIZED, "idem-g", "{}", Instant.now());

        LoanScheduleRecord wrongTenantUpdate = new LoanScheduleRecord(
                tenantB, "LN-STORE-GUARD", new BigDecimal("4000.00"), new BigDecimal("0.1200"),
                5, LocalDate.of(2027, 3, 1), 2L, List.of());
        assertThatThrownBy(() -> store.saveScheduleAndOutboxAtomically(wrongTenantUpdate, 1L, dummyEvt))
                .isInstanceOf(SecurityException.class);

        LoanScheduleRecord missingLoanUpdate = new LoanScheduleRecord(
                tenantA, "LN-NO-SUCH", new BigDecimal("4000.00"), new BigDecimal("0.1200"),
                5, LocalDate.of(2027, 3, 1), 2L, List.of());
        assertThatThrownBy(() -> store.saveScheduleAndOutboxAtomically(missingLoanUpdate, 1L, dummyEvt))
                .isInstanceOf(SecurityException.class);

        LoanScheduleRecord staleUpdate = new LoanScheduleRecord(
                tenantA, "LN-STORE-GUARD", new BigDecimal("4000.00"), new BigDecimal("0.1200"),
                5, LocalDate.of(2027, 3, 1), 2L, List.of());
        assertThatThrownBy(() -> store.saveScheduleAndOutboxAtomically(staleUpdate, seeded.version() + 10L, dummyEvt))
                .isInstanceOf(OptimisticLockException.class);
    }

    @Test
    void postgresForceRlsIsolatesPrepaymentsAndReamortizedSchedulesAcrossTenants() throws Exception {
        Path root = Path.of("").toAbsolutePath().normalize();
        if (!Files.isDirectory(root.resolve("lending-runtime"))) {
            root = root.getParent();
        }
        String migrationSql = Files.readString(
                root.resolve("lending-runtime/src/main/resources/db/migration/V2__lend_partial_prepayment_rls_and_outbox.sql"),
                StandardCharsets.UTF_8);

        try (PostgreSQLContainer<?> pg = new PostgreSQLContainer<>(
                DockerImageName.parse("postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d")
                        .asCompatibleSubstituteFor("postgres"))
                .withDatabaseName("lend_rls_test")
                .withUsername("postgres")
                .withPassword("pg_ephemeral_rls")) {
            pg.start();

            String appUser = "lend_rls_app";
            String appCred = UUID.randomUUID().toString().replace("-", "");
            try (Connection adminConn = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
                 Statement stmt = adminConn.createStatement()) {
                stmt.execute(migrationSql);
                stmt.execute("CREATE ROLE " + appUser + " LOGIN NOSUPERUSER NOBYPASSRLS PASSWORD '" + appCred + "'");
                stmt.execute("GRANT USAGE ON SCHEMA public TO " + appUser);
                stmt.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON lend_loan_prepayments, lend_loan_reamortized_schedules TO " + appUser);
            }

            UUID tenantA = UUID.randomUUID();
            UUID tenantB = UUID.randomUUID();
            try (Connection appConn = DriverManager.getConnection(pg.getJdbcUrl(), appUser, appCred)) {
                appConn.setAutoCommit(false);

                // Tenant A inserts prepayment and schedule under app.current_tenant = tenantA
                setTenant(appConn, tenantA.toString());
                try (PreparedStatement ps = appConn.prepareStatement("""
                        INSERT INTO lend_loan_prepayments
                            (tenant_id, id, loan_id, prepayment_amount, remaining_principal, version, idempotency_key)
                        VALUES (?::uuid, 'prep-1', 'LN-RLS-1', 2500.00, 7500.00, 2, 'idem-rls-1')
                        """)) {
                    ps.setString(1, tenantA.toString());
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = appConn.prepareStatement("""
                        INSERT INTO lend_loan_reamortized_schedules
                            (tenant_id, id, prepayment_id, loan_id, instalment_number, due_date, principal_amount, interest_amount, total_amount)
                        VALUES (?::uuid, 'sch-1', 'prep-1', 'LN-RLS-1', 1, DATE '2027-02-15', 625.00, 75.00, 700.00)
                        """)) {
                    ps.setString(1, tenantA.toString());
                    ps.executeUpdate();
                }
                assertThat(countRows(appConn, "lend_loan_prepayments")).isEqualTo(1);
                assertThat(countRows(appConn, "lend_loan_reamortized_schedules")).isEqualTo(1);
                appConn.commit();

                // Tenant B session sees 0 rows of Tenant A
                setTenant(appConn, tenantB.toString());
                assertThat(countRows(appConn, "lend_loan_prepayments")).isZero();
                assertThat(countRows(appConn, "lend_loan_reamortized_schedules")).isZero();

                // Cross-tenant INSERT under Tenant B session violates RLS WITH CHECK
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = appConn.prepareStatement("""
                            INSERT INTO lend_loan_prepayments
                                (tenant_id, id, loan_id, prepayment_amount, remaining_principal, version, idempotency_key)
                            VALUES (?::uuid, 'prep-x', 'LN-RLS-1', 100.00, 7400.00, 3, 'idem-rls-x')
                            """)) {
                        ps.setString(1, tenantA.toString());
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                appConn.rollback();

                // Unset app.current_tenant fails closed (0 rows visible)
                setTenant(appConn, "");
                assertThat(countRows(appConn, "lend_loan_prepayments")).isZero();
                assertThat(countRows(appConn, "lend_loan_reamortized_schedules")).isZero();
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
