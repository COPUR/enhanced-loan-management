-- ELMS-141: Salary transfer interest rate discount ledger & transactional outbox under PostgreSQL RLS
-- Enforces composite (tenant_id, id) keys, @Version optimistic locking, and fail-closed RLS.

CREATE TABLE IF NOT EXISTS loan_rate_discount_ledger (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    annual_interest_rate NUMERIC(8, 4) NOT NULL,
    floor_interest_rate NUMERIC(8, 4) NOT NULL,
    min_consecutive_salary_deposits INTEGER NOT NULL,
    min_monthly_salary_threshold NUMERIC(19, 2) NOT NULL,
    eligible_margin_discount NUMERIC(8, 4) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id)
);

CREATE TABLE IF NOT EXISTS loan_rate_discount_outbox (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    event_type VARCHAR(128) NOT NULL DEFAULT 'evt.ln.loan.rate-discount-applied.v1',
    payload JSONB NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    CONSTRAINT fk_rate_discount_outbox_loan
        FOREIGN KEY (tenant_id, loan_id)
        REFERENCES loan_rate_discount_ledger (tenant_id, id)
);

ALTER TABLE loan_rate_discount_ledger ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_rate_discount_ledger FORCE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS loan_rate_discount_ledger_tenant_isolation ON loan_rate_discount_ledger;
CREATE POLICY loan_rate_discount_ledger_tenant_isolation
    ON loan_rate_discount_ledger
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_rate_discount_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_rate_discount_outbox FORCE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS loan_rate_discount_outbox_tenant_isolation ON loan_rate_discount_outbox;
CREATE POLICY loan_rate_discount_outbox_tenant_isolation
    ON loan_rate_discount_outbox
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
