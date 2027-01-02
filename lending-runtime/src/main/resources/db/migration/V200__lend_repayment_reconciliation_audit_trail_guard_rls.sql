-- ELMS-200: Loan repayment schedule reconciliation and principal-interest balance check audit trail guard under PostgreSQL 17 FORCE RLS
-- Enforces composite (tenant_id, id) primary keys, UNIQUE (tenant_id, loan_id, trail_sequence),
-- UNIQUE (tenant_id, loan_id, checkpoint_number), before/after principal-interest balance conservation CHECK constraints,
-- retention lock CHECK constraints, append-only tamper-evident triggers on both records and checkpoints,
-- and fail-closed tenant RLS across all three tables.

CREATE TABLE IF NOT EXISTS loan_repayment_audit_trail_records (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    trail_sequence BIGINT NOT NULL CHECK (trail_sequence >= 1),
    transition_type VARCHAR(32) NOT NULL CHECK (transition_type IN (
        'REPAYMENT_ALLOCATED',
        'REPAYMENT_PAYOFF_SETTLED',
        'REPAYMENT_REPLAY_ATTESTED',
        'CHECKPOINT_SEALED'
    )),
    idempotency_key VARCHAR(128) NOT NULL,
    payload_fingerprint CHAR(64) NOT NULL,
    payment_amount NUMERIC(19, 2) NOT NULL CHECK (payment_amount >= 0),
    principal_applied NUMERIC(19, 2) NOT NULL CHECK (principal_applied >= 0),
    interest_applied NUMERIC(19, 2) NOT NULL CHECK (interest_applied >= 0),
    remaining_principal_before NUMERIC(19, 2) NOT NULL CHECK (remaining_principal_before >= 0),
    remaining_principal_after NUMERIC(19, 2) NOT NULL CHECK (remaining_principal_after >= 0),
    remaining_interest_before NUMERIC(19, 2) NOT NULL CHECK (remaining_interest_before >= 0),
    remaining_interest_after NUMERIC(19, 2) NOT NULL CHECK (remaining_interest_after >= 0),
    schedule_digest_before CHAR(64) NOT NULL,
    schedule_digest_after CHAR(64) NOT NULL,
    ledger_version_before BIGINT NOT NULL CHECK (ledger_version_before >= 0),
    ledger_version_after BIGINT NOT NULL CHECK (ledger_version_after >= 0),
    currency CHAR(3) NOT NULL,
    actor_role VARCHAR(64) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    previous_hash VARCHAR(64) NOT NULL,
    record_hash CHAR(64) NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, loan_id, trail_sequence),
    CONSTRAINT chk_repayment_audit_trail_allocation_conservation CHECK (
        (transition_type IN ('REPAYMENT_ALLOCATED', 'REPAYMENT_PAYOFF_SETTLED')
            AND payment_amount > 0
            AND principal_applied + interest_applied = payment_amount
            AND remaining_principal_before - principal_applied = remaining_principal_after
            AND remaining_interest_before - interest_applied = remaining_interest_after)
        OR
        (transition_type IN ('REPAYMENT_REPLAY_ATTESTED', 'CHECKPOINT_SEALED')
            AND principal_applied = 0
            AND interest_applied = 0
            AND remaining_principal_before = remaining_principal_after
            AND remaining_interest_before = remaining_interest_after
            AND schedule_digest_before = schedule_digest_after)
    )
);

CREATE OR REPLACE FUNCTION reject_repayment_audit_trail_records_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'loan_repayment_audit_trail_records is append-only; UPDATE and DELETE are forbidden';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_repayment_audit_trail_records_append_only ON loan_repayment_audit_trail_records;
CREATE TRIGGER trg_repayment_audit_trail_records_append_only
    BEFORE UPDATE OR DELETE ON loan_repayment_audit_trail_records
    FOR EACH ROW EXECUTE FUNCTION reject_repayment_audit_trail_records_mutation();

CREATE TABLE IF NOT EXISTS loan_repayment_audit_trail_checkpoints (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    checkpoint_number BIGINT NOT NULL CHECK (checkpoint_number >= 1),
    from_sequence BIGINT NOT NULL CHECK (from_sequence >= 1),
    to_sequence BIGINT NOT NULL CHECK (to_sequence >= from_sequence),
    checkpoint_root_hash CHAR(64) NOT NULL,
    cumulative_principal_paid NUMERIC(19, 2) NOT NULL CHECK (cumulative_principal_paid >= 0),
    cumulative_interest_paid NUMERIC(19, 2) NOT NULL CHECK (cumulative_interest_paid >= 0),
    remaining_principal NUMERIC(19, 2) NOT NULL CHECK (remaining_principal >= 0),
    remaining_interest NUMERIC(19, 2) NOT NULL CHECK (remaining_interest >= 0),
    sealed_by_role VARCHAR(64) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    sealed_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    retention_locked_until TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, loan_id, checkpoint_number),
    CONSTRAINT chk_repayment_audit_checkpoint_retention_lock
        CHECK (retention_locked_until > sealed_at)
);

CREATE OR REPLACE FUNCTION reject_repayment_audit_trail_checkpoints_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'loan_repayment_audit_trail_checkpoints is append-only; UPDATE and DELETE are forbidden';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_repayment_audit_trail_checkpoints_append_only ON loan_repayment_audit_trail_checkpoints;
CREATE TRIGGER trg_repayment_audit_trail_checkpoints_append_only
    BEFORE UPDATE OR DELETE ON loan_repayment_audit_trail_checkpoints
    FOR EACH ROW EXECUTE FUNCTION reject_repayment_audit_trail_checkpoints_mutation();

CREATE TABLE IF NOT EXISTS loan_repayment_audit_trail_outbox (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    event_type VARCHAR(128) NOT NULL DEFAULT 'evt.ln.loan.repayment-reconciliation-audit-trail-recorded.v1',
    payload JSONB NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id)
);

ALTER TABLE loan_repayment_audit_trail_records ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_audit_trail_records FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_audit_trail_records_tenant_isolation ON loan_repayment_audit_trail_records;
CREATE POLICY loan_repayment_audit_trail_records_tenant_isolation
    ON loan_repayment_audit_trail_records
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_repayment_audit_trail_checkpoints ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_audit_trail_checkpoints FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_audit_trail_checkpoints_tenant_isolation ON loan_repayment_audit_trail_checkpoints;
CREATE POLICY loan_repayment_audit_trail_checkpoints_tenant_isolation
    ON loan_repayment_audit_trail_checkpoints
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_repayment_audit_trail_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_audit_trail_outbox FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_audit_trail_outbox_tenant_isolation ON loan_repayment_audit_trail_outbox;
CREATE POLICY loan_repayment_audit_trail_outbox_tenant_isolation
    ON loan_repayment_audit_trail_outbox
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
