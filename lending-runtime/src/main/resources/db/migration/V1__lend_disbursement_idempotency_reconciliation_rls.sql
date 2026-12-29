-- ELMS-150: Loan disbursement idempotency guard, double-entry ledger, and transactional outbox under PostgreSQL RLS
-- Enforces composite (tenant_id, id) keys, UNIQUE (tenant_id, idempotency_key), optimistic locking, and fail-closed RLS.

CREATE TABLE IF NOT EXISTS loan_disbursement_ledger (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    status VARCHAR(32) NOT NULL CHECK (status IN ('APPROVED', 'DISBURSED')),
    approved_principal NUMERIC(19, 2) NOT NULL CHECK (approved_principal > 0),
    currency CHAR(3) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id)
);

CREATE TABLE IF NOT EXISTS loan_disbursement_idempotency (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    payload_fingerprint CHAR(64) NOT NULL,
    receipt_json JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT fk_disbursement_idem_loan
        FOREIGN KEY (tenant_id, loan_id)
        REFERENCES loan_disbursement_ledger (tenant_id, id)
);

CREATE TABLE IF NOT EXISTS loan_disbursement_journal_entries (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    entry_side VARCHAR(16) NOT NULL CHECK (entry_side IN ('DEBIT', 'CREDIT')),
    account_code VARCHAR(64) NOT NULL,
    amount NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    currency CHAR(3) NOT NULL,
    posted_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    CONSTRAINT fk_disbursement_journal_loan
        FOREIGN KEY (tenant_id, loan_id)
        REFERENCES loan_disbursement_ledger (tenant_id, id)
);

CREATE TABLE IF NOT EXISTS loan_disbursement_outbox (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    event_type VARCHAR(128) NOT NULL DEFAULT 'evt.ln.loan.disbursed.v1',
    payload JSONB NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    CONSTRAINT fk_disbursement_outbox_loan
        FOREIGN KEY (tenant_id, loan_id)
        REFERENCES loan_disbursement_ledger (tenant_id, id)
);

ALTER TABLE loan_disbursement_ledger ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_disbursement_ledger FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_disbursement_ledger_tenant_isolation ON loan_disbursement_ledger;
CREATE POLICY loan_disbursement_ledger_tenant_isolation
    ON loan_disbursement_ledger
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_disbursement_idempotency ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_disbursement_idempotency FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_disbursement_idempotency_tenant_isolation ON loan_disbursement_idempotency;
CREATE POLICY loan_disbursement_idempotency_tenant_isolation
    ON loan_disbursement_idempotency
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_disbursement_journal_entries ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_disbursement_journal_entries FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_disbursement_journal_tenant_isolation ON loan_disbursement_journal_entries;
CREATE POLICY loan_disbursement_journal_tenant_isolation
    ON loan_disbursement_journal_entries
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_disbursement_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_disbursement_outbox FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_disbursement_outbox_tenant_isolation ON loan_disbursement_outbox;
CREATE POLICY loan_disbursement_outbox_tenant_isolation
    ON loan_disbursement_outbox
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
