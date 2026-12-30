package com.loanmanagement.runtime.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loanmanagement.dashboard.domain.model.AuthenticatedCaller;
import com.loanmanagement.dashboard.domain.model.HitlCreditOffer;
import com.loanmanagement.dashboard.domain.model.LoanSnapshot;
import com.loanmanagement.dashboard.domain.model.WalletSnapshot;
import com.loanmanagement.dashboard.infrastructure.adapter.persistence.SeededDryRunLendingDashboardRepository;
import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

@Component
public class LendRuntimeSchemaInitializer {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public LendRuntimeSchemaInitializer(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void ensureSchemaAndSeed() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_customers (
                    customer_ref VARCHAR(64) PRIMARY KEY,
                    kyc_passed BOOLEAN NOT NULL,
                    updated_at TIMESTAMP NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_wallets (
                    wallet_id VARCHAR(64) PRIMARY KEY,
                    tenant_id VARCHAR(64) NOT NULL,
                    customer_ref VARCHAR(64) NOT NULL,
                    status VARCHAR(24) NOT NULL,
                    balance_minor_units BIGINT NOT NULL,
                    currency VARCHAR(3) NOT NULL,
                    top_ups_total DOUBLE PRECISION NOT NULL DEFAULT 0,
                    checkout_total DOUBLE PRECISION NOT NULL DEFAULT 0,
                    refunds_total DOUBLE PRECISION NOT NULL DEFAULT 0,
                    bnpl_limit DOUBLE PRECISION NOT NULL DEFAULT 0,
                    bnpl_utilized DOUBLE PRECISION NOT NULL DEFAULT 0,
                    cashback_balance DOUBLE PRECISION NOT NULL DEFAULT 0,
                    cashback_clawed_back DOUBLE PRECISION NOT NULL DEFAULT 0,
                    next_instalment DOUBLE PRECISION NOT NULL DEFAULT 0,
                    next_instalment_date DATE NOT NULL,
                    entry_count INT NOT NULL,
                    updated_at TIMESTAMP NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_wallet_orders (
                    order_id VARCHAR(64) PRIMARY KEY,
                    wallet_id VARCHAR(64) NOT NULL,
                    paid_minor_units BIGINT NOT NULL,
                    refunded_minor_units BIGINT NOT NULL,
                    currency VARCHAR(3) NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_idempotency (
                    idem_key VARCHAR(128) PRIMARY KEY,
                    payload_hash VARCHAR(128) NOT NULL,
                    response_json TEXT NOT NULL,
                    created_at TIMESTAMP NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_disclosures (
                    disclosure_id VARCHAR(64) PRIMARY KEY,
                    offer_ref VARCHAR(64),
                    customer_ref VARCHAR(64) NOT NULL,
                    currency VARCHAR(3) NOT NULL,
                    principal_minor BIGINT NOT NULL,
                    term_months INT NOT NULL,
                    monthly_rate_bps INT NOT NULL,
                    effective_apr_bps INT NOT NULL,
                    bsmv_minor BIGINT NOT NULL,
                    kkdf_minor BIGINT NOT NULL,
                    total_interest_minor BIGINT NOT NULL,
                    total_repayment_minor BIGINT NOT NULL,
                    issued_at TIMESTAMP NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_loans (
                    loan_id VARCHAR(64) PRIMARY KEY,
                    tenant_id VARCHAR(64) NOT NULL,
                    customer_ref VARCHAR(64) NOT NULL,
                    lender_name VARCHAR(120) NOT NULL,
                    currency VARCHAR(3) NOT NULL,
                    principal_minor BIGINT NOT NULL,
                    apr_pct DOUBLE PRECISION NOT NULL,
                    term_months INT NOT NULL,
                    monthly_instalment DOUBLE PRECISION NOT NULL,
                    paid_instalments INT NOT NULL,
                    due_instalments INT NOT NULL,
                    on_time_instalments INT NOT NULL,
                    days_past_due INT NOT NULL,
                    delinquency_bucket VARCHAR(32) NOT NULL,
                    total_repayment_minor BIGINT NOT NULL,
                    outstanding_minor BIGINT NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    created_at TIMESTAMP NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_hitl_approvals (
                    approval_id VARCHAR(64) PRIMARY KEY,
                    tenant_id VARCHAR(64) NOT NULL,
                    offer_id VARCHAR(64) NOT NULL,
                    request_id VARCHAR(64) NOT NULL,
                    customer_ref VARCHAR(64) NOT NULL,
                    lender_name VARCHAR(120) NOT NULL,
                    currency VARCHAR(8) NOT NULL,
                    offer_amount DOUBLE PRECISION NOT NULL,
                    apr_pct DOUBLE PRECISION NOT NULL,
                    fee_total DOUBLE PRECISION NOT NULL,
                    total_repayable DOUBLE PRECISION NOT NULL,
                    term_months INT NOT NULL,
                    monthly_instalment DOUBLE PRECISION NOT NULL,
                    kfs_disclosed BOOLEAN NOT NULL,
                    autonomous_binding BOOLEAN NOT NULL,
                    mandate_id VARCHAR(64) NOT NULL,
                    traceparent VARCHAR(128) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    expires_at TIMESTAMP NOT NULL,
                    decided_at TIMESTAMP,
                    decided_by VARCHAR(128),
                    decision_reason VARCHAR(512),
                    schedule_json TEXT NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_dashboard_idempotency (
                    scoped_key VARCHAR(256) PRIMARY KEY,
                    payload_hash VARCHAR(128) NOT NULL,
                    http_status INT NOT NULL,
                    offer_json TEXT,
                    error_code VARCHAR(64),
                    error_detail VARCHAR(512),
                    stored_at TIMESTAMP NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_outbox_events (
                    event_id VARCHAR(64) PRIMARY KEY,
                    tenant_id VARCHAR(64) NOT NULL,
                    event_type VARCHAR(128) NOT NULL,
                    source VARCHAR(256) NOT NULL,
                    occurred_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    traceparent VARCHAR(128) NOT NULL,
                    aggregate_id VARCHAR(128) NOT NULL,
                    payload_json TEXT NOT NULL,
                    dead_lettered BOOLEAN NOT NULL,
                    published_at TIMESTAMP WITH TIME ZONE
                )
                """);
        jdbcTemplate.execute("ALTER TABLE lend_outbox_events ADD COLUMN IF NOT EXISTS published_at TIMESTAMP WITH TIME ZONE");
        jdbcTemplate.execute("ALTER TABLE lend_outbox_events ADD COLUMN IF NOT EXISTS claimed_by VARCHAR(64)");
        jdbcTemplate.execute("ALTER TABLE lend_wallets ADD COLUMN IF NOT EXISTS version BIGINT DEFAULT 0 NOT NULL");
        jdbcTemplate.execute("ALTER TABLE lend_idempotency ADD COLUMN IF NOT EXISTS tenant_id VARCHAR(64)");
        jdbcTemplate.execute("ALTER TABLE lend_idempotency ADD COLUMN IF NOT EXISTS expires_at TIMESTAMP WITH TIME ZONE");
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_loan_instalments (
                    loan_id VARCHAR(64) NOT NULL,
                    tenant_id VARCHAR(64) NOT NULL,
                    instalment_no INT NOT NULL,
                    due_date DATE NOT NULL,
                    amount_minor BIGINT NOT NULL,
                    principal_minor BIGINT NOT NULL,
                    interest_minor BIGINT NOT NULL,
                    bsmv_minor BIGINT NOT NULL,
                    kkdf_minor BIGINT NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (loan_id, instalment_no)
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_bnpl_limits (
                    limit_id VARCHAR(64) PRIMARY KEY,
                    tenant_id VARCHAR(64) NOT NULL,
                    customer_ref VARCHAR(64) NOT NULL,
                    merchant_id VARCHAR(64) NOT NULL,
                    approved_limit_minor BIGINT NOT NULL,
                    utilized_minor BIGINT NOT NULL,
                    currency VARCHAR(3) NOT NULL,
                    max_instalments INT NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    assigned_at TIMESTAMP WITH TIME ZONE NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_bnpl_purchases (
                    purchase_id VARCHAR(64) PRIMARY KEY,
                    limit_id VARCHAR(64) NOT NULL,
                    merchant_id VARCHAR(64) NOT NULL,
                    order_id VARCHAR(64) NOT NULL,
                    principal_minor BIGINT NOT NULL,
                    currency VARCHAR(3) NOT NULL,
                    instalments_count INT NOT NULL,
                    funding_rail VARCHAR(32) NOT NULL,
                    funding_ref VARCHAR(128) NOT NULL,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_bnpl_instalments (
                    purchase_id VARCHAR(64) NOT NULL,
                    instalment_no INT NOT NULL,
                    due_date DATE NOT NULL,
                    amount_minor BIGINT NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    retry_attempt INT NOT NULL,
                    collection_ref VARCHAR(64),
                    last_failure_reason VARCHAR(128),
                    next_retry_at TIMESTAMP WITH TIME ZONE,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (purchase_id, instalment_no)
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_marketplace_sessions (
                    request_id VARCHAR(64) PRIMARY KEY,
                    customer_ref VARCHAR(64) NOT NULL,
                    wallet_id VARCHAR(64) NOT NULL,
                    requested_amount_minor BIGINT NOT NULL,
                    currency VARCHAR(3) NOT NULL,
                    requested_term_months INT NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    pre_limit_expires_at TIMESTAMP WITH TIME ZONE NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_marketplace_offers (
                    offer_id VARCHAR(64) PRIMARY KEY,
                    request_id VARCHAR(64) NOT NULL,
                    rank_order INT NOT NULL,
                    bank_code VARCHAR(32) NOT NULL,
                    bank_name VARCHAR(120) NOT NULL,
                    principal_minor BIGINT NOT NULL,
                    currency VARCHAR(3) NOT NULL,
                    term_months INT NOT NULL,
                    nominal_annual_rate_bps INT NOT NULL,
                    bsmv_minor BIGINT NOT NULL,
                    kkdf_minor BIGINT NOT NULL,
                    bsmv_rate_bps INT NOT NULL,
                    kkdf_rate_bps INT NOT NULL,
                    effective_annual_apr_bps INT NOT NULL,
                    total_interest_minor BIGINT NOT NULL,
                    monthly_installment_minor BIGINT NOT NULL,
                    total_repayment_minor BIGINT NOT NULL,
                    expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    status VARCHAR(32) NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_marketplace_disbursements (
                    disbursement_id VARCHAR(64) PRIMARY KEY,
                    request_id VARCHAR(64) NOT NULL,
                    offer_id VARCHAR(64) NOT NULL,
                    bank_code VARCHAR(32) NOT NULL,
                    wallet_id VARCHAR(64) NOT NULL,
                    amount_minor BIGINT NOT NULL,
                    currency VARCHAR(3) NOT NULL,
                    bank_channel_ref VARCHAR(128) NOT NULL,
                    status VARCHAR(48) NOT NULL,
                    compensation_ref VARCHAR(128),
                    occurred_at TIMESTAMP WITH TIME ZONE NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE UNIQUE INDEX IF NOT EXISTS uq_lend_mkt_disb_req_offer
                    ON lend_marketplace_disbursements (request_id, offer_id)
                """);
        jdbcTemplate.execute("ALTER TABLE lend_loans ADD COLUMN IF NOT EXISTS paid_off_at TIMESTAMP WITH TIME ZONE");
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_loan_payments (
                    payment_id VARCHAR(64) PRIMARY KEY,
                    loan_id VARCHAR(64) NOT NULL,
                    tenant_id VARCHAR(64) NOT NULL,
                    idempotency_key VARCHAR(128) NOT NULL,
                    amount_minor BIGINT NOT NULL,
                    currency VARCHAR(3) NOT NULL,
                    outstanding_before_minor BIGINT NOT NULL,
                    outstanding_after_minor BIGINT NOT NULL,
                    payment_kind VARCHAR(24) NOT NULL,
                    status VARCHAR(24) NOT NULL,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE UNIQUE INDEX IF NOT EXISTS uq_lend_loan_payments_idem
                    ON lend_loan_payments (tenant_id, loan_id, idempotency_key)
                """);
        jdbcTemplate.execute("ALTER TABLE lend_bnpl_purchases ADD COLUMN IF NOT EXISTS tenant_id VARCHAR(64)");
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_bnpl_collection_ledger (
                    collection_id VARCHAR(64) NOT NULL,
                    purchase_id VARCHAR(64) NOT NULL,
                    instalment_no INT NOT NULL,
                    tenant_id VARCHAR(64) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    attempt_count INT NOT NULL,
                    funding_rail VARCHAR(32) NOT NULL,
                    funding_ref VARCHAR(128) NOT NULL,
                    amount_minor BIGINT NOT NULL,
                    collection_ref VARCHAR(64),
                    last_reason_code VARCHAR(128),
                    next_retry_at TIMESTAMP WITH TIME ZONE,
                    lease_expires_at TIMESTAMP WITH TIME ZONE,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (purchase_id, instalment_no)
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_bnpl_collection_attempts (
                    purchase_id VARCHAR(64) NOT NULL,
                    instalment_no INT NOT NULL,
                    attempt_no INT NOT NULL,
                    funding_rail VARCHAR(32) NOT NULL,
                    funding_ref VARCHAR(128) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    collection_ref VARCHAR(64),
                    reason_code VARCHAR(128),
                    attempted_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (purchase_id, instalment_no, attempt_no)
                )
                """);
        seedInitialDataIfEmpty();
        seedMarketplaceExpiredFixtureIfMissing();
    }

    private void seedInitialDataIfEmpty() {
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM lend_hitl_approvals", Integer.class);
        if (count != null && count > 0) {
            return;
        }
        SeededDryRunLendingDashboardRepository seed = new SeededDryRunLendingDashboardRepository();
        Timestamp now = Timestamp.from(Instant.now());

        for (String tenant : List.of(AuthenticatedCaller.DEFAULT_TENANT, "tenant-other-isolated")) {
            for (WalletSnapshot w : seed.findWallets(tenant, null)) {
                jdbcTemplate.update("""
                        INSERT INTO lend_wallets (
                            wallet_id, tenant_id, customer_ref, status, balance_minor_units, currency,
                            top_ups_total, checkout_total, refunds_total, bnpl_limit, bnpl_utilized,
                            cashback_balance, cashback_clawed_back, next_instalment, next_instalment_date,
                            entry_count, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                        w.walletId(), w.tenantId(), w.customerRef(), w.status().name(),
                        Math.round(w.balanceAed() * 100.0), w.currency(),
                        w.topUpsTotalAed(), w.checkoutTotalAed(), w.refundsTotalAed(),
                        w.bnplGrantedLimitAed(), w.bnplUtilizedAed(), w.cashbackBalanceAed(),
                        w.cashbackClawedBackAed(), w.nextInstalmentAed(),
                        java.sql.Date.valueOf(w.nextInstalmentDueDate()), w.topUpCount(), now);
            }
            for (LoanSnapshot l : seed.findLoans(tenant, null)) {
                jdbcTemplate.update("""
                        INSERT INTO lend_loans (
                            loan_id, tenant_id, customer_ref, lender_name, currency, principal_minor,
                            apr_pct, term_months, monthly_instalment, paid_instalments, due_instalments,
                            on_time_instalments, days_past_due, delinquency_bucket, total_repayment_minor,
                            outstanding_minor, status, created_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                        l.loanId(), l.tenantId(), l.customerRef(), l.lenderName(), l.currency(),
                        Math.round(l.principalAed() * 100.0), l.aprPct(), l.termMonths(),
                        l.monthlyInstalmentAed(), l.paidInstalments(), l.dueInstalments(),
                        l.onTimeInstalments(), l.daysPastDue(), l.delinquencyBucket().name(),
                        Math.round(l.principalAed() * 100.0), Math.round(l.principalAed() * 100.0),
                        l.status().name(), now);
            }
            for (HitlCreditOffer o : seed.findHitlOffers(tenant, null)) {
                jdbcTemplate.update("""
                        INSERT INTO lend_hitl_approvals (
                            approval_id, tenant_id, offer_id, request_id, customer_ref, lender_name,
                            currency, offer_amount, apr_pct, fee_total, total_repayable, term_months,
                            monthly_instalment, kfs_disclosed, autonomous_binding, mandate_id,
                            traceparent, status, expires_at, decided_at, decided_by, decision_reason, schedule_json
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                        o.approvalId(), o.tenantId(), o.offerId(), o.requestId(), o.customerRef(),
                        o.lenderName(), o.currency(), o.offerAmountAed(), o.aprPct(), o.feeTotalAed(),
                        o.totalRepayableAed(), o.termMonths(), o.monthlyInstalmentAed(),
                        o.kfsDisclosed(), o.autonomousBinding(), o.mandateId(), o.traceparent(),
                        o.status().name(), Timestamp.from(o.expiresAtUtc()),
                        o.decidedAtUtc() != null ? Timestamp.from(o.decidedAtUtc()) : null,
                        o.decidedBy(), o.decisionReason(), writeScheduleJson(o));
            }
        }
    }

    private void seedMarketplaceExpiredFixtureIfMissing() {
        Integer existing = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM lend_marketplace_sessions WHERE request_id = 'REQ-EXPIRED-16D'",
                Integer.class);
        if (existing != null && existing > 0) {
            return;
        }
        Instant now = Instant.now();
        Instant createdAt = now.minus(java.time.Duration.ofDays(16));
        Instant expiredAt = now.minus(java.time.Duration.ofDays(1));
        String conflictSession = SqlConflictSupport.isPostgreSql(jdbcTemplate)
                ? " ON CONFLICT (request_id) DO NOTHING" : "";
        String conflictOffer = SqlConflictSupport.isPostgreSql(jdbcTemplate)
                ? " ON CONFLICT (offer_id) DO NOTHING" : "";
        jdbcTemplate.update("""
                INSERT INTO lend_marketplace_sessions (
                    request_id, customer_ref, wallet_id, requested_amount_minor, currency,
                    requested_term_months, status, created_at, pre_limit_expires_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """ + conflictSession,
                "REQ-EXPIRED-16D", "cust_expired_16d", "wal_expired_16d", 2_000_000L, "TRY",
                12, "OPEN", Timestamp.from(createdAt), Timestamp.from(expiredAt));
        jdbcTemplate.update("""
                INSERT INTO lend_marketplace_offers (
                    offer_id, request_id, rank_order, bank_code, bank_name, principal_minor,
                    currency, term_months, nominal_annual_rate_bps, bsmv_minor, kkdf_minor,
                    bsmv_rate_bps, kkdf_rate_bps, effective_annual_apr_bps, total_interest_minor,
                    monthly_installment_minor, total_repayment_minor, expires_at, status
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """ + conflictOffer,
                "OFF-EXPIRED-16D", "REQ-EXPIRED-16D", 0, "GARANTI", "Garanti BBVA", 2_000_000L,
                "TRY", 12, 3_600, 108_000L, 108_000L,
                1_500, 1_500, 4_680, 720_000L,
                244_667L, 2_936_000L, Timestamp.from(expiredAt), "ACTIVE");
    }

    private String writeScheduleJson(HitlCreditOffer offer) {
        try {
            return objectMapper.writeValueAsString(offer.instalmentPreview());
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize offer schedule", ex);
        }
    }
}
