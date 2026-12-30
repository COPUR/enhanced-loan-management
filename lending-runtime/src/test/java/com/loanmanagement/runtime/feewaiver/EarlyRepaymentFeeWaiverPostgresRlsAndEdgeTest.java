package com.loanmanagement.runtime.feewaiver;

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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Real PostgreSQL 17 FORCE RLS isolation and full edge-branch coverage verification
 * for ELMS-140 early repayment fee calculation & hardship waiver governance.
 */
class EarlyRepaymentFeeWaiverPostgresRlsAndEdgeTest {

    @Test
    void coversFeeValidationBlankReasonMissingLedgerExcessWaiverAndStoreGuards() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        InMemoryFeeWaiverStore store = new InMemoryFeeWaiverStore();
        EarlyRepaymentFeeWaiverService service = new EarlyRepaymentFeeWaiverService(store);

        assertThatThrownBy(() -> service.calculateEarlyRepaymentFee(BigDecimal.ZERO, new BigDecimal("0.02")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.calculateEarlyRepaymentFee(new BigDecimal("1000.00"), new BigDecimal("-0.01")))
                .isInstanceOf(IllegalArgumentException.class);

        FeeLedgerRecord seeded = store.seedFeeLedger(
                tenantA, "LN-140-EDGE", new BigDecimal("300.00"), new BigDecimal("1000.00"));

        assertThatThrownBy(() -> service.applyHardshipWaiver(
                tenantA, "LN-140-EDGE", new BigDecimal("100.00"), "HARDSHIP", null, 1L, "idem-null-role"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> service.applyHardshipWaiver(
                tenantA, "LN-140-EDGE", new BigDecimal("100.00"), "   ", "ROLE_WAIVER_APPROVER", 1L, "idem-blank-reason"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.applyHardshipWaiver(
                tenantA, "LN-140-EDGE", BigDecimal.ZERO, "HARDSHIP", "ROLE_WAIVER_APPROVER", 1L, "idem-zero-waiver"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.applyHardshipWaiver(
                tenantA, "LN-140-MISSING", new BigDecimal("100.00"), "HARDSHIP", "ROLE_WAIVER_APPROVER", 1L, "idem-missing"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.applyHardshipWaiver(
                tenantA, "LN-140-EDGE", new BigDecimal("500.00"), "HARDSHIP", "ROLE_WAIVER_APPROVER", 1L, "idem-exceed-fee"))
                .isInstanceOf(IllegalArgumentException.class);

        FeeWaiverOutboxEvent dummyEvt = new FeeWaiverOutboxEvent(
                UUID.randomUUID(), tenantA, "LN-140-EDGE",
                EarlyRepaymentFeeWaiverService.EVENT_FEE_WAIVED, "idem-g", "{}", Instant.now());

        FeeLedgerRecord wrongTenant = new FeeLedgerRecord(
                tenantB, "LN-140-EDGE", new BigDecimal("200.00"), new BigDecimal("1000.00"), 2L);
        assertThatThrownBy(() -> store.saveFeeLedgerAndOutboxAtomically(wrongTenant, 1L, dummyEvt))
                .isInstanceOf(SecurityException.class);

        FeeLedgerRecord missingLoan = new FeeLedgerRecord(
                tenantA, "LN-140-NO-SUCH", new BigDecimal("200.00"), new BigDecimal("1000.00"), 2L);
        assertThatThrownBy(() -> store.saveFeeLedgerAndOutboxAtomically(missingLoan, 1L, dummyEvt))
                .isInstanceOf(SecurityException.class);

        FeeLedgerRecord staleUpdate = new FeeLedgerRecord(
                tenantA, "LN-140-EDGE", new BigDecimal("200.00"), new BigDecimal("1000.00"), 2L);
        assertThatThrownBy(() -> store.saveFeeLedgerAndOutboxAtomically(staleUpdate, seeded.version() + 5L, dummyEvt))
                .isInstanceOf(OptimisticLockException.class);
    }

    @Test
    void postgresForceRlsIsolatesFeeLedgersAndWaiverAuditAcrossTenants() throws Exception {
        Path root = Path.of("").toAbsolutePath().normalize();
        if (!Files.isDirectory(root.resolve("lending-runtime"))) {
            root = root.getParent();
        }
        String migrationSql = Files.readString(
                root.resolve("lending-runtime/src/main/resources/db/migration/V3__lend_early_repayment_fee_waiver_rls.sql"),
                StandardCharsets.UTF_8);

        try (PostgreSQLContainer<?> pg = new PostgreSQLContainer<>(
                DockerImageName.parse("postgres@sha256:f2f98726820d0342055351c6e9d36e705f5bfffb3dd53ff556325114b08afb6d")
                        .asCompatibleSubstituteFor("postgres"))
                .withDatabaseName("lend_fee_rls_test")
                .withUsername("postgres")
                .withPassword("pg_ephemeral_fee_rls")) {
            pg.start();

            String appUser = "lend_fee_rls_app";
            String appCred = UUID.randomUUID().toString().replace("-", "");
            try (Connection adminConn = DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
                 Statement stmt = adminConn.createStatement()) {
                stmt.execute(migrationSql);
                stmt.execute("CREATE ROLE " + appUser + " LOGIN NOSUPERUSER NOBYPASSRLS PASSWORD '" + appCred + "'");
                stmt.execute("GRANT USAGE ON SCHEMA public TO " + appUser);
                stmt.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON lend_early_repayment_fee_ledgers, lend_fee_waiver_audit TO " + appUser);
            }

            UUID tenantA = UUID.randomUUID();
            UUID tenantB = UUID.randomUUID();
            try (Connection appConn = DriverManager.getConnection(pg.getJdbcUrl(), appUser, appCred)) {
                appConn.setAutoCommit(false);

                setTenant(appConn, tenantA.toString());
                try (PreparedStatement ps = appConn.prepareStatement("""
                        INSERT INTO lend_early_repayment_fee_ledgers
                            (tenant_id, id, loan_id, outstanding_fee, tenant_waiver_policy_limit, version)
                        VALUES (?::uuid, 'fl-1', 'LN-140-RLS-1', 450.00, 1000.00, 1)
                        """)) {
                    ps.setString(1, tenantA.toString());
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = appConn.prepareStatement("""
                        INSERT INTO lend_fee_waiver_audit
                            (tenant_id, id, fee_ledger_id, loan_id, waived_amount, hardship_reason, approved_by_role, idempotency_key)
                        VALUES (?::uuid, 'fwa-1', 'fl-1', 'LN-140-RLS-1', 450.00, 'HARDSHIP_MEDICAL', 'ROLE_WAIVER_APPROVER', 'idem-fwa-1')
                        """)) {
                    ps.setString(1, tenantA.toString());
                    ps.executeUpdate();
                }
                assertThat(countRows(appConn, "lend_early_repayment_fee_ledgers")).isEqualTo(1);
                assertThat(countRows(appConn, "lend_fee_waiver_audit")).isEqualTo(1);
                appConn.commit();

                // Tenant B sees 0 rows of Tenant A
                setTenant(appConn, tenantB.toString());
                assertThat(countRows(appConn, "lend_early_repayment_fee_ledgers")).isZero();
                assertThat(countRows(appConn, "lend_fee_waiver_audit")).isZero();

                // Cross-tenant INSERT fails RLS WITH CHECK
                assertThatThrownBy(() -> {
                    try (PreparedStatement ps = appConn.prepareStatement("""
                            INSERT INTO lend_early_repayment_fee_ledgers
                                (tenant_id, id, loan_id, outstanding_fee, tenant_waiver_policy_limit, version)
                            VALUES (?::uuid, 'fl-x', 'LN-140-RLS-1', 100.00, 1000.00, 1)
                            """)) {
                        ps.setString(1, tenantA.toString());
                        ps.executeUpdate();
                    }
                }).isInstanceOf(SQLException.class);
                appConn.rollback();

                // Unset app.current_tenant fails closed (0 rows)
                setTenant(appConn, "");
                assertThat(countRows(appConn, "lend_early_repayment_fee_ledgers")).isZero();
                assertThat(countRows(appConn, "lend_fee_waiver_audit")).isZero();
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
