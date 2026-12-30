-- ELMS-162: Loan disbursement idempotency guard and double-entry ledger reconciliation
-- Enforces fail-closed PostgreSQL Row-Level Security (RLS), composite tenant PKs/FKs,
-- double-entry DEBIT/CREDIT constraints, optimistic locking version, idempotency uniqueness,
-- and transactional outbox event persistence.

CREATE TABLE IF NOT EXISTS lend_disbursement_account (
    tenant_id            UUID           NOT NULL,
    loan_id              UUID           NOT NULL,
    borrower_account_ref VARCHAR(128)   NOT NULL,
    currency             VARCHAR(3)     NOT NULL,
    approved_principal   NUMERIC(18, 2) NOT NULL CHECK (approved_principal > 0),
    disbursed_amount     NUMERIC(18, 2) NOT NULL DEFAULT 0 CHECK (disbursed_amount >= 0 AND disbursed_amount <= approved_principal),
    status               VARCHAR(24)    NOT NULL CHECK (status IN ('APPROVED', 'DISBURSED', 'CANCELLED')),
    version              BIGINT         NOT NULL DEFAULT 0 CHECK (version >= 0),
    updated_at           TIMESTAMPTZ    NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, loan_id)
);

CREATE TABLE IF NOT EXISTS lend_disbursement_ledger_posting (
    tenant_id       UUID           NOT NULL,
    posting_id      UUID           NOT NULL,
    loan_id         UUID           NOT NULL,
    idempotency_key VARCHAR(128)   NOT NULL,
    account_ref     VARCHAR(128)   NOT NULL,
    entry_side      VARCHAR(16)    NOT NULL CHECK (entry_side IN ('DEBIT', 'CREDIT')),
    amount          NUMERIC(18, 2) NOT NULL CHECK (amount > 0),
    currency        VARCHAR(3)     NOT NULL,
    posted_at       TIMESTAMPTZ    NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, posting_id),
    FOREIGN KEY (tenant_id, loan_id) REFERENCES lend_disbursement_account (tenant_id, loan_id)
);

CREATE TABLE IF NOT EXISTS lend_disbursement_idempotency (
    tenant_id           UUID         NOT NULL,
    idempotency_key     VARCHAR(128) NOT NULL,
    loan_id             UUID         NOT NULL,
    request_fingerprint VARCHAR(256) NOT NULL,
    receipt_json        JSONB        NOT NULL,
    recorded_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, idempotency_key),
    FOREIGN KEY (tenant_id, loan_id) REFERENCES lend_disbursement_account (tenant_id, loan_id)
);

CREATE TABLE IF NOT EXISTS lend_disbursement_outbox (
    tenant_id       UUID         NOT NULL,
    event_id        UUID         NOT NULL,
    loan_id         UUID         NOT NULL,
    event_type      VARCHAR(128) NOT NULL DEFAULT 'evt.ln.loan.disbursement-reconciled.v1',
    idempotency_key VARCHAR(128) NOT NULL,
    payload_json    JSONB        NOT NULL,
    status          VARCHAR(24)  NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'PUBLISHED', 'FAILED')),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, event_id),
    FOREIGN KEY (tenant_id, loan_id) REFERENCES lend_disbursement_account (tenant_id, loan_id)
);

CREATE INDEX IF NOT EXISTS idx_lend_disbursement_outbox_pending
    ON lend_disbursement_outbox (status, created_at)
    WHERE status = 'PENDING';

ALTER TABLE lend_disbursement_account ENABLE ROW LEVEL SECURITY;
ALTER TABLE lend_disbursement_account FORCE ROW LEVEL SECURITY;
CREATE POLICY lend_disbursement_account_tenant_isolation ON lend_disbursement_account
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE lend_disbursement_ledger_posting ENABLE ROW LEVEL SECURITY;
ALTER TABLE lend_disbursement_ledger_posting FORCE ROW LEVEL SECURITY;
CREATE POLICY lend_disbursement_ledger_posting_tenant_isolation ON lend_disbursement_ledger_posting
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE lend_disbursement_idempotency ENABLE ROW LEVEL SECURITY;
ALTER TABLE lend_disbursement_idempotency FORCE ROW LEVEL SECURITY;
CREATE POLICY lend_disbursement_idempotency_tenant_isolation ON lend_disbursement_idempotency
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE lend_disbursement_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE lend_disbursement_outbox FORCE ROW LEVEL SECURITY;
CREATE POLICY lend_disbursement_outbox_tenant_isolation ON lend_disbursement_outbox
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
