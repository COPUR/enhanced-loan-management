-- ELMS-185: Loan repayment schedule reconciliation and principal-interest balance check audit trail under PostgreSQL FORCE RLS
-- Enforces composite (tenant_id, id) keys, UNIQUE (tenant_id, idempotency_key), UNIQUE (tenant_id, loan_id, sequence_number),
-- principal-interest balance conservation CHECK constraints, append-only tamper-evident audit trigger, optimistic locking,
-- and fail-closed tenant RLS across all five tables.

CREATE TABLE IF NOT EXISTS loan_repayment_audit_ledger (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    currency CHAR(3) NOT NULL,
    original_principal NUMERIC(19, 2) NOT NULL CHECK (original_principal > 0),
    remaining_principal NUMERIC(19, 2) NOT NULL CHECK (remaining_principal >= 0),
    total_interest_accrued NUMERIC(19, 2) NOT NULL CHECK (total_interest_accrued >= 0),
    total_principal_paid NUMERIC(19, 2) NOT NULL DEFAULT 0.00 CHECK (total_principal_paid >= 0),
    total_interest_paid NUMERIC(19, 2) NOT NULL DEFAULT 0.00 CHECK (total_interest_paid >= 0),
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'PAID_OFF')),
    version BIGINT NOT NULL DEFAULT 0,
    last_audit_sequence BIGINT NOT NULL DEFAULT 0 CHECK (last_audit_sequence >= 0),
    last_audit_hash VARCHAR(64) NOT NULL DEFAULT 'GENESIS',
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    CONSTRAINT chk_repayment_audit_principal_conservation
        CHECK (remaining_principal + total_principal_paid = original_principal)
);

CREATE TABLE IF NOT EXISTS loan_repayment_audit_installments (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    installment_number INTEGER NOT NULL CHECK (installment_number >= 1),
    scheduled_principal NUMERIC(19, 2) NOT NULL CHECK (scheduled_principal >= 0),
    scheduled_interest NUMERIC(19, 2) NOT NULL CHECK (scheduled_interest >= 0),
    paid_principal NUMERIC(19, 2) NOT NULL DEFAULT 0.00 CHECK (paid_principal >= 0 AND paid_principal <= scheduled_principal),
    paid_interest NUMERIC(19, 2) NOT NULL DEFAULT 0.00 CHECK (paid_interest >= 0 AND paid_interest <= scheduled_interest),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, loan_id, installment_number),
    CONSTRAINT fk_repayment_audit_inst_loan
        FOREIGN KEY (tenant_id, loan_id)
        REFERENCES loan_repayment_audit_ledger (tenant_id, id)
);

CREATE TABLE IF NOT EXISTS loan_repayment_audit_idempotency (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    payload_fingerprint CHAR(64) NOT NULL,
    receipt_json JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT fk_repayment_audit_idem_loan
        FOREIGN KEY (tenant_id, loan_id)
        REFERENCES loan_repayment_audit_ledger (tenant_id, id)
);

CREATE TABLE IF NOT EXISTS loan_repayment_audit_trail (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    sequence_number BIGINT NOT NULL CHECK (sequence_number >= 1),
    transition_type VARCHAR(64) NOT NULL CHECK (transition_type IN ('REPAYMENT_APPLIED', 'REPAYMENT_REPLAYED', 'REPAYMENT_PAID_OFF')),
    outcome VARCHAR(32) NOT NULL CHECK (outcome IN ('ACCEPTED', 'REPLAYED', 'REJECTED')),
    idempotency_key VARCHAR(128) NOT NULL,
    payload_fingerprint CHAR(64) NOT NULL,
    payment_amount NUMERIC(19, 2) NOT NULL CHECK (payment_amount > 0),
    principal_applied NUMERIC(19, 2) NOT NULL CHECK (principal_applied >= 0),
    interest_applied NUMERIC(19, 2) NOT NULL CHECK (interest_applied >= 0),
    remaining_principal_after NUMERIC(19, 2) NOT NULL CHECK (remaining_principal_after >= 0),
    remaining_interest_after NUMERIC(19, 2) NOT NULL CHECK (remaining_interest_after >= 0),
    currency CHAR(3) NOT NULL,
    actor_role VARCHAR(64) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    previous_hash VARCHAR(64) NOT NULL,
    entry_hash CHAR(64) NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, loan_id, sequence_number),
    CONSTRAINT chk_repayment_audit_split_sum
        CHECK (principal_applied + interest_applied = payment_amount),
    CONSTRAINT fk_repayment_audit_trail_loan
        FOREIGN KEY (tenant_id, loan_id)
        REFERENCES loan_repayment_audit_ledger (tenant_id, id)
);

CREATE OR REPLACE FUNCTION reject_repayment_audit_trail_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'loan_repayment_audit_trail is append-only; UPDATE and DELETE are forbidden';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_repayment_audit_trail_append_only ON loan_repayment_audit_trail;
CREATE TRIGGER trg_repayment_audit_trail_append_only
    BEFORE UPDATE OR DELETE ON loan_repayment_audit_trail
    FOR EACH ROW EXECUTE FUNCTION reject_repayment_audit_trail_mutation();

CREATE TABLE IF NOT EXISTS loan_repayment_audit_outbox (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    event_type VARCHAR(128) NOT NULL DEFAULT 'evt.ln.loan.repayment-reconciliation-audit-recorded.v1',
    payload JSONB NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    CONSTRAINT fk_repayment_audit_outbox_loan
        FOREIGN KEY (tenant_id, loan_id)
        REFERENCES loan_repayment_audit_ledger (tenant_id, id)
);

ALTER TABLE loan_repayment_audit_ledger ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_audit_ledger FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_audit_ledger_tenant_isolation ON loan_repayment_audit_ledger;
CREATE POLICY loan_repayment_audit_ledger_tenant_isolation
    ON loan_repayment_audit_ledger
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_repayment_audit_installments ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_audit_installments FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_audit_installments_tenant_isolation ON loan_repayment_audit_installments;
CREATE POLICY loan_repayment_audit_installments_tenant_isolation
    ON loan_repayment_audit_installments
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_repayment_audit_idempotency ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_audit_idempotency FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_audit_idem_tenant_isolation ON loan_repayment_audit_idempotency;
CREATE POLICY loan_repayment_audit_idem_tenant_isolation
    ON loan_repayment_audit_idempotency
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_repayment_audit_trail ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_audit_trail FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_audit_trail_tenant_isolation ON loan_repayment_audit_trail;
CREATE POLICY loan_repayment_audit_trail_tenant_isolation
    ON loan_repayment_audit_trail
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_repayment_audit_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_audit_outbox FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_audit_outbox_tenant_isolation ON loan_repayment_audit_outbox;
CREATE POLICY loan_repayment_audit_outbox_tenant_isolation
    ON loan_repayment_audit_outbox
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
