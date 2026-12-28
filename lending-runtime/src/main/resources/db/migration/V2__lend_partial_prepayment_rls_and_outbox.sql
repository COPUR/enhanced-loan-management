-- ELMS-139: Partial loan prepayment, re-amortized schedule, and atomic outbox with PostgreSQL FORCE RLS

CREATE TABLE IF NOT EXISTS lend_loan_prepayments (
    tenant_id UUID NOT NULL,
    id VARCHAR(64) NOT NULL,
    loan_id VARCHAR(64) NOT NULL,
    prepayment_amount NUMERIC(19, 2) NOT NULL CHECK (prepayment_amount > 0),
    remaining_principal NUMERIC(19, 2) NOT NULL CHECK (remaining_principal >= 0),
    version BIGINT NOT NULL DEFAULT 1,
    idempotency_key VARCHAR(128) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS lend_loan_reamortized_schedules (
    tenant_id UUID NOT NULL,
    id VARCHAR(64) NOT NULL,
    prepayment_id VARCHAR(64) NOT NULL,
    loan_id VARCHAR(64) NOT NULL,
    instalment_number INT NOT NULL,
    due_date DATE NOT NULL,
    principal_amount NUMERIC(19, 2) NOT NULL,
    interest_amount NUMERIC(19, 2) NOT NULL,
    total_amount NUMERIC(19, 2) NOT NULL,
    PRIMARY KEY (tenant_id, id),
    CONSTRAINT fk_lend_schedule_prepayment
        FOREIGN KEY (tenant_id, prepayment_id)
        REFERENCES lend_loan_prepayments (tenant_id, id)
);

ALTER TABLE lend_loan_prepayments ENABLE ROW LEVEL SECURITY;
ALTER TABLE lend_loan_prepayments FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS lend_loan_prepayments_tenant_isolation ON lend_loan_prepayments;
CREATE POLICY lend_loan_prepayments_tenant_isolation ON lend_loan_prepayments
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE lend_loan_reamortized_schedules ENABLE ROW LEVEL SECURITY;
ALTER TABLE lend_loan_reamortized_schedules FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS lend_loan_reamortized_schedules_tenant_isolation ON lend_loan_reamortized_schedules;
CREATE POLICY lend_loan_reamortized_schedules_tenant_isolation ON lend_loan_reamortized_schedules
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
