-- ELMS-153: Loan repayment schedule reconciliation, principal-interest balance guard, and transactional outbox under PostgreSQL RLS
-- Enforces composite (tenant_id, id) keys, non-negative balance CHECK constraints, optimistic locking, and fail-closed RLS.

CREATE TABLE IF NOT EXISTS loan_repayment_ledger (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    original_principal NUMERIC(19, 2) NOT NULL CHECK (original_principal > 0),
    remaining_principal NUMERIC(19, 2) NOT NULL CHECK (remaining_principal >= 0),
    accrued_interest NUMERIC(19, 2) NOT NULL CHECK (accrued_interest >= 0),
    currency CHAR(3) NOT NULL,
    status VARCHAR(32) NOT NULL CHECK (status IN ('ACTIVE', 'PAID_OFF')),
    version BIGINT NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id)
);

CREATE TABLE IF NOT EXISTS loan_repayment_installments (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    installment_number INTEGER NOT NULL CHECK (installment_number >= 1),
    scheduled_principal NUMERIC(19, 2) NOT NULL CHECK (scheduled_principal >= 0),
    scheduled_interest NUMERIC(19, 2) NOT NULL CHECK (scheduled_interest >= 0),
    paid_principal NUMERIC(19, 2) NOT NULL DEFAULT 0 CHECK (paid_principal >= 0),
    paid_interest NUMERIC(19, 2) NOT NULL DEFAULT 0 CHECK (paid_interest >= 0),
    settled BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, loan_id, installment_number),
    CONSTRAINT fk_repayment_installment_loan
        FOREIGN KEY (tenant_id, loan_id)
        REFERENCES loan_repayment_ledger (tenant_id, id)
);

CREATE TABLE IF NOT EXISTS loan_repayment_idempotency (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    payload_fingerprint CHAR(64) NOT NULL,
    receipt_json JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT fk_repayment_idem_loan
        FOREIGN KEY (tenant_id, loan_id)
        REFERENCES loan_repayment_ledger (tenant_id, id)
);

CREATE TABLE IF NOT EXISTS loan_repayment_outbox (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    event_type VARCHAR(128) NOT NULL DEFAULT 'evt.ln.loan.repayment-reconciled.v1',
    payload JSONB NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    CONSTRAINT fk_repayment_outbox_loan
        FOREIGN KEY (tenant_id, loan_id)
        REFERENCES loan_repayment_ledger (tenant_id, id)
);

ALTER TABLE loan_repayment_ledger ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_ledger FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_ledger_tenant_isolation ON loan_repayment_ledger;
CREATE POLICY loan_repayment_ledger_tenant_isolation
    ON loan_repayment_ledger
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_repayment_installments ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_installments FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_installments_tenant_isolation ON loan_repayment_installments;
CREATE POLICY loan_repayment_installments_tenant_isolation
    ON loan_repayment_installments
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_repayment_idempotency ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_idempotency FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_idempotency_tenant_isolation ON loan_repayment_idempotency;
CREATE POLICY loan_repayment_idempotency_tenant_isolation
    ON loan_repayment_idempotency
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_repayment_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_outbox FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_outbox_tenant_isolation ON loan_repayment_outbox;
CREATE POLICY loan_repayment_outbox_tenant_isolation
    ON loan_repayment_outbox
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
