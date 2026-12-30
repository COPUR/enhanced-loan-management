-- ELMS-182: Loan disbursement idempotency guard and ledger reconciliation audit trail under PostgreSQL FORCE RLS
-- Enforces composite (tenant_id, id) keys, UNIQUE (tenant_id, idempotency_key), UNIQUE (tenant_id, loan_id, sequence_number),
-- append-only tamper-evident audit trigger, optimistic locking, and fail-closed tenant RLS.

CREATE TABLE IF NOT EXISTS loan_disbursement_audit_ledger (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    approved_principal NUMERIC(19, 2) NOT NULL CHECK (approved_principal > 0),
    currency CHAR(3) NOT NULL,
    disbursed BOOLEAN NOT NULL DEFAULT FALSE,
    version BIGINT NOT NULL DEFAULT 0,
    last_audit_sequence BIGINT NOT NULL DEFAULT 0 CHECK (last_audit_sequence >= 0),
    last_audit_hash VARCHAR(64) NOT NULL DEFAULT 'GENESIS',
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id)
);

CREATE TABLE IF NOT EXISTS loan_disbursement_audit_idempotency (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    payload_fingerprint CHAR(64) NOT NULL,
    receipt_json JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT fk_disb_audit_idem_loan
        FOREIGN KEY (tenant_id, loan_id)
        REFERENCES loan_disbursement_audit_ledger (tenant_id, id)
);

CREATE TABLE IF NOT EXISTS loan_disbursement_audit_trail (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    sequence_number BIGINT NOT NULL CHECK (sequence_number >= 1),
    transition_type VARCHAR(64) NOT NULL,
    outcome VARCHAR(32) NOT NULL CHECK (outcome IN ('ACCEPTED', 'REPLAYED', 'REJECTED')),
    idempotency_key VARCHAR(128) NOT NULL,
    payload_fingerprint CHAR(64) NOT NULL,
    principal_amount NUMERIC(19, 2) NOT NULL CHECK (principal_amount > 0),
    currency CHAR(3) NOT NULL,
    actor_role VARCHAR(64) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    previous_hash VARCHAR(64) NOT NULL,
    entry_hash CHAR(64) NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, loan_id, sequence_number),
    CONSTRAINT fk_disb_audit_trail_loan
        FOREIGN KEY (tenant_id, loan_id)
        REFERENCES loan_disbursement_audit_ledger (tenant_id, id)
);

CREATE OR REPLACE FUNCTION reject_disbursement_audit_trail_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'loan_disbursement_audit_trail is append-only; UPDATE and DELETE are forbidden';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_disb_audit_trail_append_only ON loan_disbursement_audit_trail;
CREATE TRIGGER trg_disb_audit_trail_append_only
    BEFORE UPDATE OR DELETE ON loan_disbursement_audit_trail
    FOR EACH ROW EXECUTE FUNCTION reject_disbursement_audit_trail_mutation();

CREATE TABLE IF NOT EXISTS loan_disbursement_audit_outbox (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    event_type VARCHAR(128) NOT NULL DEFAULT 'evt.ln.loan.disbursement-audit-recorded.v1',
    payload JSONB NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    CONSTRAINT fk_disb_audit_outbox_loan
        FOREIGN KEY (tenant_id, loan_id)
        REFERENCES loan_disbursement_audit_ledger (tenant_id, id)
);

ALTER TABLE loan_disbursement_audit_ledger ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_disbursement_audit_ledger FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_disb_audit_ledger_tenant_isolation ON loan_disbursement_audit_ledger;
CREATE POLICY loan_disb_audit_ledger_tenant_isolation
    ON loan_disbursement_audit_ledger
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_disbursement_audit_idempotency ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_disbursement_audit_idempotency FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_disb_audit_idem_tenant_isolation ON loan_disbursement_audit_idempotency;
CREATE POLICY loan_disb_audit_idem_tenant_isolation
    ON loan_disbursement_audit_idempotency
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_disbursement_audit_trail ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_disbursement_audit_trail FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_disb_audit_trail_tenant_isolation ON loan_disbursement_audit_trail;
CREATE POLICY loan_disb_audit_trail_tenant_isolation
    ON loan_disbursement_audit_trail
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_disbursement_audit_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_disbursement_audit_outbox FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_disb_audit_outbox_tenant_isolation ON loan_disbursement_audit_outbox;
CREATE POLICY loan_disb_audit_outbox_tenant_isolation
    ON loan_disbursement_audit_outbox
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
