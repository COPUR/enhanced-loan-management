-- ELMS-140: Early loan repayment fee ledger & hardship waiver governance with PostgreSQL FORCE RLS

CREATE TABLE IF NOT EXISTS lend_early_repayment_fee_ledgers (
    tenant_id UUID NOT NULL,
    id VARCHAR(64) NOT NULL,
    loan_id VARCHAR(64) NOT NULL,
    outstanding_fee NUMERIC(19, 2) NOT NULL CHECK (outstanding_fee >= 0),
    tenant_waiver_policy_limit NUMERIC(19, 2) NOT NULL CHECK (tenant_waiver_policy_limit >= 0),
    version BIGINT NOT NULL DEFAULT 1,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id)
);

CREATE TABLE IF NOT EXISTS lend_fee_waiver_audit (
    tenant_id UUID NOT NULL,
    id VARCHAR(64) NOT NULL,
    fee_ledger_id VARCHAR(64) NOT NULL,
    loan_id VARCHAR(64) NOT NULL,
    waived_amount NUMERIC(19, 2) NOT NULL CHECK (waived_amount > 0),
    hardship_reason VARCHAR(256) NOT NULL,
    approved_by_role VARCHAR(64) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT fk_lend_fee_waiver_ledger
        FOREIGN KEY (tenant_id, fee_ledger_id)
        REFERENCES lend_early_repayment_fee_ledgers (tenant_id, id)
);

ALTER TABLE lend_early_repayment_fee_ledgers ENABLE ROW LEVEL SECURITY;
ALTER TABLE lend_early_repayment_fee_ledgers FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS lend_fee_ledgers_tenant_isolation ON lend_early_repayment_fee_ledgers;
CREATE POLICY lend_fee_ledgers_tenant_isolation ON lend_early_repayment_fee_ledgers
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE lend_fee_waiver_audit ENABLE ROW LEVEL SECURITY;
ALTER TABLE lend_fee_waiver_audit FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS lend_fee_waiver_audit_tenant_isolation ON lend_fee_waiver_audit;
CREATE POLICY lend_fee_waiver_audit_tenant_isolation ON lend_fee_waiver_audit
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
