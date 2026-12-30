-- ELMS-157: Loan repayment schedule reconciliation and principal-interest balance check
-- Enforces fail-closed PostgreSQL Row-Level Security (RLS), composite tenant FKs,
-- non-negative remaining principal CHECK constraint, optimistic locking version column,
-- idempotency uniqueness, and transactional outbox event persistence.

CREATE TABLE IF NOT EXISTS lend_repayment_ledger (
    tenant_id              UUID           NOT NULL,
    loan_id                UUID           NOT NULL,
    currency               VARCHAR(3)     NOT NULL,
    original_principal     NUMERIC(18, 2) NOT NULL CHECK (original_principal > 0),
    remaining_principal    NUMERIC(18, 2) NOT NULL CHECK (remaining_principal >= 0),
    total_interest_accrued NUMERIC(18, 2) NOT NULL CHECK (total_interest_accrued >= 0),
    total_interest_paid    NUMERIC(18, 2) NOT NULL CHECK (total_interest_paid >= 0),
    total_principal_paid   NUMERIC(18, 2) NOT NULL CHECK (total_principal_paid >= 0),
    status                 VARCHAR(24)    NOT NULL CHECK (status IN ('ACTIVE', 'PAID_OFF')),
    version                BIGINT         NOT NULL DEFAULT 0 CHECK (version >= 0),
    updated_at             TIMESTAMPTZ    NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, loan_id),
    CONSTRAINT chk_repayment_principal_conservation
        CHECK (total_principal_paid + remaining_principal = original_principal)
);

CREATE TABLE IF NOT EXISTS lend_repayment_schedule_installment (
    tenant_id           UUID           NOT NULL,
    loan_id             UUID           NOT NULL,
    installment_number  INTEGER        NOT NULL CHECK (installment_number > 0),
    scheduled_principal NUMERIC(18, 2) NOT NULL CHECK (scheduled_principal >= 0),
    scheduled_interest  NUMERIC(18, 2) NOT NULL CHECK (scheduled_interest >= 0),
    paid_principal      NUMERIC(18, 2) NOT NULL DEFAULT 0 CHECK (paid_principal >= 0 AND paid_principal <= scheduled_principal),
    paid_interest       NUMERIC(18, 2) NOT NULL DEFAULT 0 CHECK (paid_interest >= 0 AND paid_interest <= scheduled_interest),
    settled             BOOLEAN        NOT NULL DEFAULT FALSE,
    PRIMARY KEY (tenant_id, loan_id, installment_number),
    FOREIGN KEY (tenant_id, loan_id) REFERENCES lend_repayment_ledger (tenant_id, loan_id)
);

CREATE TABLE IF NOT EXISTS lend_repayment_idempotency (
    tenant_id           UUID         NOT NULL,
    idempotency_key     VARCHAR(128) NOT NULL,
    loan_id             UUID         NOT NULL,
    request_fingerprint VARCHAR(256) NOT NULL,
    receipt_json        JSONB        NOT NULL,
    recorded_at         TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, idempotency_key),
    FOREIGN KEY (tenant_id, loan_id) REFERENCES lend_repayment_ledger (tenant_id, loan_id)
);

CREATE TABLE IF NOT EXISTS lend_repayment_outbox (
    tenant_id       UUID         NOT NULL,
    event_id        UUID         NOT NULL,
    loan_id         UUID         NOT NULL,
    event_type      VARCHAR(128) NOT NULL DEFAULT 'evt.ln.loan.repayment-reconciled.v1',
    idempotency_key VARCHAR(128) NOT NULL,
    payload_json    JSONB        NOT NULL,
    status          VARCHAR(24)  NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'PUBLISHED', 'FAILED')),
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, event_id),
    FOREIGN KEY (tenant_id, loan_id) REFERENCES lend_repayment_ledger (tenant_id, loan_id)
);

CREATE INDEX IF NOT EXISTS idx_lend_repayment_outbox_pending
    ON lend_repayment_outbox (status, created_at)
    WHERE status = 'PENDING';

ALTER TABLE lend_repayment_ledger ENABLE ROW LEVEL SECURITY;
ALTER TABLE lend_repayment_ledger FORCE ROW LEVEL SECURITY;
CREATE POLICY lend_repayment_ledger_tenant_isolation ON lend_repayment_ledger
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE lend_repayment_schedule_installment ENABLE ROW LEVEL SECURITY;
ALTER TABLE lend_repayment_schedule_installment FORCE ROW LEVEL SECURITY;
CREATE POLICY lend_repayment_schedule_installment_tenant_isolation ON lend_repayment_schedule_installment
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE lend_repayment_idempotency ENABLE ROW LEVEL SECURITY;
ALTER TABLE lend_repayment_idempotency FORCE ROW LEVEL SECURITY;
CREATE POLICY lend_repayment_idempotency_tenant_isolation ON lend_repayment_idempotency
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE lend_repayment_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE lend_repayment_outbox FORCE ROW LEVEL SECURITY;
CREATE POLICY lend_repayment_outbox_tenant_isolation ON lend_repayment_outbox
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
