package com.loanmanagement.acceptance.infrastructure;

import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class LendSchemaInitializer {

    private final JdbcTemplate jdbcTemplate;

    public LendSchemaInitializer(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @PostConstruct
    public void ensureSchema() {
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_customers (
                    customer_ref VARCHAR(64) PRIMARY KEY,
                    kyc_passed BOOLEAN NOT NULL,
                    updated_at TIMESTAMPTZ NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_wallets (
                    wallet_id VARCHAR(64) PRIMARY KEY,
                    customer_ref VARCHAR(64) NOT NULL,
                    status VARCHAR(24) NOT NULL,
                    balance_minor_units BIGINT NOT NULL,
                    currency VARCHAR(3) NOT NULL,
                    entry_count INT NOT NULL,
                    updated_at TIMESTAMPTZ NOT NULL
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
                    created_at TIMESTAMPTZ NOT NULL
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
                    issued_at TIMESTAMPTZ NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_loans (
                    loan_id VARCHAR(64) PRIMARY KEY,
                    customer_ref VARCHAR(64) NOT NULL,
                    currency VARCHAR(3) NOT NULL,
                    principal_minor BIGINT NOT NULL,
                    term_months INT NOT NULL,
                    total_repayment_minor BIGINT NOT NULL,
                    outstanding_minor BIGINT NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    created_at TIMESTAMPTZ NOT NULL
                )
                """);
        jdbcTemplate.execute("""
                CREATE TABLE IF NOT EXISTS lend_loan_installments (
                    loan_id VARCHAR(64) NOT NULL,
                    installment_number INT NOT NULL,
                    due_date DATE NOT NULL,
                    amount_minor BIGINT NOT NULL,
                    status VARCHAR(24) NOT NULL,
                    PRIMARY KEY (loan_id, installment_number)
                )
                """);
    }

    public void truncateAll() {
        jdbcTemplate.execute(
                "TRUNCATE TABLE lend_loan_installments, lend_loans, lend_disclosures, "
                        + "lend_idempotency, lend_wallet_orders, lend_wallets, lend_customers");
    }
}
