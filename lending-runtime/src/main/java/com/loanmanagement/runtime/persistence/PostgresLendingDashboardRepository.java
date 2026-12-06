package com.loanmanagement.runtime.persistence;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.dashboard.domain.model.DelinquencyBucket;
import com.loanmanagement.dashboard.domain.model.EnvironmentMode;
import com.loanmanagement.dashboard.domain.model.HealthStatus;
import com.loanmanagement.dashboard.domain.model.HitlApprovalStatus;
import com.loanmanagement.dashboard.domain.model.HitlCreditOffer;
import com.loanmanagement.dashboard.domain.model.InstalmentScheduleItem;
import com.loanmanagement.dashboard.domain.model.LoanSnapshot;
import com.loanmanagement.dashboard.domain.model.LoanStatus;
import com.loanmanagement.dashboard.domain.model.OperationalMetricsSnapshot;
import com.loanmanagement.dashboard.domain.model.WalletSnapshot;
import com.loanmanagement.dashboard.domain.model.WalletStatus;
import com.loanmanagement.dashboard.domain.port.LendingDashboardRepository;
import com.loanmanagement.runtime.config.LendingRuntimeProperties;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
@Primary
@DependsOn("lendRuntimeSchemaInitializer")
public class PostgresLendingDashboardRepository implements LendingDashboardRepository {

    private static final TypeReference<List<InstalmentScheduleItem>> SCHEDULE_TYPE = new TypeReference<>() {};

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final LendingRuntimeProperties properties;

    public PostgresLendingDashboardRepository(
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            LendingRuntimeProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    @Override
    public OperationalMetricsSnapshot loadOperationalMetrics(String tenantId) {
        Integer completedCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM lend_loans WHERE tenant_id = ?", Integer.class, tenantId);
        return new OperationalMetricsSnapshot(
                "svc-ln-enhanced-loan-management",
                properties.isDryRun() ? EnvironmentMode.DRY_RUN : EnvironmentMode.LIVE,
                properties.isDryRun(),
                HealthStatus.HEALTHY,
                99.98,
                64.2,
                148.0,
                312.0,
                0.08,
                0,
                0,
                completedCount != null ? 90 + completedCount : 90,
                0,
                properties.isDryRun() ? 18 : 0,
                Instant.now());
    }

    @Override
    public List<WalletSnapshot> findWallets(String tenantId, WalletStatus statusFilter) {
        if (statusFilter == null) {
            return jdbcTemplate.query(
                    "SELECT * FROM lend_wallets WHERE tenant_id = ? ORDER BY wallet_id",
                    (rs, rowNum) -> mapWallet(rs),
                    tenantId);
        }
        return jdbcTemplate.query(
                "SELECT * FROM lend_wallets WHERE tenant_id = ? AND status = ? ORDER BY wallet_id",
                (rs, rowNum) -> mapWallet(rs),
                tenantId,
                statusFilter.name());
    }

    @Override
    public List<LoanSnapshot> findLoans(String tenantId, LoanStatus statusFilter) {
        return findLoans(tenantId, statusFilter, null);
    }

    @Override
    public List<LoanSnapshot> findLoans(String tenantId, LoanStatus statusFilter, String customerRef) {
        String trimmedCustomer = (customerRef != null && !customerRef.isBlank()) ? customerRef.trim() : null;
        if (statusFilter == null && trimmedCustomer == null) {
            return jdbcTemplate.query(
                    "SELECT * FROM lend_loans WHERE tenant_id = ? ORDER BY loan_id",
                    (rs, rowNum) -> mapLoan(rs),
                    tenantId);
        }
        if (statusFilter != null && trimmedCustomer == null) {
            return jdbcTemplate.query(
                    "SELECT * FROM lend_loans WHERE tenant_id = ? AND status = ? ORDER BY loan_id",
                    (rs, rowNum) -> mapLoan(rs),
                    tenantId,
                    statusFilter.name());
        }
        if (statusFilter == null) {
            return jdbcTemplate.query(
                    "SELECT * FROM lend_loans WHERE tenant_id = ? AND customer_ref = ? ORDER BY loan_id",
                    (rs, rowNum) -> mapLoan(rs),
                    tenantId,
                    trimmedCustomer);
        }
        return jdbcTemplate.query(
                "SELECT * FROM lend_loans WHERE tenant_id = ? AND status = ? AND customer_ref = ? ORDER BY loan_id",
                (rs, rowNum) -> mapLoan(rs),
                tenantId,
                statusFilter.name(),
                trimmedCustomer);
    }

    @Override
    public List<HitlCreditOffer> findHitlOffers(String tenantId, HitlApprovalStatus statusFilter) {
        if (statusFilter == null) {
            return jdbcTemplate.query(
                    "SELECT * FROM lend_hitl_approvals WHERE tenant_id = ? ORDER BY approval_id",
                    (rs, rowNum) -> mapOffer(rs),
                    tenantId);
        }
        return jdbcTemplate.query(
                "SELECT * FROM lend_hitl_approvals WHERE tenant_id = ? AND status = ? ORDER BY approval_id",
                (rs, rowNum) -> mapOffer(rs),
                tenantId,
                statusFilter.name());
    }

    @Override
    public Optional<HitlCreditOffer> findHitlOfferById(String tenantId, String approvalId) {
        List<HitlCreditOffer> found = jdbcTemplate.query(
                "SELECT * FROM lend_hitl_approvals WHERE tenant_id = ? AND approval_id = ?",
                (rs, rowNum) -> mapOffer(rs),
                tenantId,
                approvalId);
        return found.stream().findFirst();
    }

    @Override
    public HitlCreditOffer saveHitlOffer(HitlCreditOffer updatedOffer) {
        jdbcTemplate.update("""
                UPDATE lend_hitl_approvals
                SET status = ?, decided_at = ?, decided_by = ?, decision_reason = ?
                WHERE tenant_id = ? AND approval_id = ?
                """,
                updatedOffer.status().name(),
                updatedOffer.decidedAtUtc() != null ? Timestamp.from(updatedOffer.decidedAtUtc()) : null,
                updatedOffer.decidedBy(),
                updatedOffer.decisionReason(),
                updatedOffer.tenantId(),
                updatedOffer.approvalId());
        return updatedOffer;
    }

    @Override
    public boolean isDryRunMode() {
        return properties.isDryRun();
    }

    private WalletSnapshot mapWallet(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new WalletSnapshot(
                rs.getString("tenant_id"),
                rs.getString("wallet_id"),
                rs.getString("customer_ref"),
                rs.getString("currency"),
                rs.getLong("balance_minor_units") / 100.0,
                rs.getDouble("top_ups_total"),
                rs.getInt("entry_count"),
                rs.getDouble("checkout_total"),
                rs.getDouble("refunds_total"),
                rs.getDouble("bnpl_limit"),
                rs.getDouble("bnpl_utilized"),
                rs.getDouble("cashback_balance"),
                rs.getDouble("cashback_clawed_back"),
                rs.getDouble("next_instalment"),
                rs.getDate("next_instalment_date").toLocalDate(),
                WalletStatus.valueOf(rs.getString("status")));
    }

    private LoanSnapshot mapLoan(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new LoanSnapshot(
                rs.getString("tenant_id"),
                rs.getString("loan_id"),
                rs.getString("customer_ref"),
                rs.getString("lender_name"),
                rs.getString("currency"),
                rs.getLong("principal_minor") / 100.0,
                rs.getDouble("apr_pct"),
                rs.getInt("term_months"),
                rs.getDouble("monthly_instalment"),
                rs.getInt("paid_instalments"),
                rs.getInt("term_months"),
                rs.getInt("due_instalments"),
                rs.getInt("on_time_instalments"),
                rs.getInt("days_past_due"),
                DelinquencyBucket.valueOf(rs.getString("delinquency_bucket")),
                LoanStatus.valueOf(rs.getString("status")));
    }

    private HitlCreditOffer mapOffer(java.sql.ResultSet rs) throws java.sql.SQLException {
        List<InstalmentScheduleItem> schedule;
        try {
            schedule = objectMapper.readValue(rs.getString("schedule_json"), SCHEDULE_TYPE);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to deserialize HITL schedule", ex);
        }
        Timestamp decidedAt = rs.getTimestamp("decided_at");
        return new HitlCreditOffer(
                rs.getString("tenant_id"),
                rs.getString("approval_id"),
                rs.getString("offer_id"),
                rs.getString("request_id"),
                rs.getString("customer_ref"),
                rs.getString("lender_name"),
                rs.getString("currency"),
                rs.getDouble("offer_amount"),
                rs.getDouble("apr_pct"),
                rs.getDouble("fee_total"),
                rs.getDouble("total_repayable"),
                rs.getInt("term_months"),
                rs.getDouble("monthly_instalment"),
                rs.getBoolean("kfs_disclosed"),
                rs.getBoolean("autonomous_binding"),
                rs.getString("mandate_id"),
                rs.getString("traceparent"),
                HitlApprovalStatus.valueOf(rs.getString("status")),
                rs.getTimestamp("expires_at").toInstant(),
                decidedAt != null ? decidedAt.toInstant() : null,
                rs.getString("decided_by"),
                rs.getString("decision_reason"),
                schedule);
    }
}
