-- ELMS-198: Loan repayment schedule reconciliation and principal-interest balance check idempotency under PostgreSQL 17 FORCE RLS
-- Enforces composite (tenant_id, id) keys, UNIQUE (tenant_id, idempotency_key), UNIQUE (tenant_id, record_id, event_sequence),
-- explicit idempotency status & retention/amount CHECK constraints, append-only tamper-evident event journal trigger,
-- optimistic locking, and fail-closed tenant RLS across all three tables.

CREATE TABLE IF NOT EXISTS loan_repayment_idempotency_records (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    payload_fingerprint CHAR(64) NOT NULL,
    payment_amount NUMERIC(19, 2) NOT NULL CHECK (payment_amount > 0),
    currency CHAR(3) NOT NULL,
    status VARCHAR(32) NOT NULL CHECK (status IN ('IN_PROGRESS', 'COMPLETED', 'REJECTED', 'EXPIRED')),
    replay_count INTEGER NOT NULL DEFAULT 0 CHECK (replay_count >= 0),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    last_event_sequence BIGINT NOT NULL DEFAULT 0 CHECK (last_event_sequence >= 0),
    last_event_hash VARCHAR(64) NOT NULL DEFAULT 'GENESIS',
    completed_receipt_json JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    expires_at TIMESTAMPTZ NOT NULL,
    lease_expires_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key),
    CONSTRAINT chk_repayment_idem_expiry_after_creation
        CHECK (expires_at > created_at)
);

CREATE TABLE IF NOT EXISTS loan_repayment_idempotency_events (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    record_id UUID NOT NULL,
    loan_id UUID NOT NULL,
    event_sequence BIGINT NOT NULL CHECK (event_sequence >= 1),
    event_type VARCHAR(32) NOT NULL CHECK (event_type IN (
        'CLAIM_ACQUIRED',
        'REPAYMENT_COMMITTED',
        'IDEMPOTENT_REPLAY',
        'CONFLICT_REJECTED',
        'IN_PROGRESS_REJECTED',
        'LEASE_RECLAIMED',
        'RECORD_EXPIRED'
    )),
    idempotency_key VARCHAR(128) NOT NULL,
    payload_fingerprint CHAR(64) NOT NULL,
    actor_role VARCHAR(64) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    detail TEXT NOT NULL DEFAULT '',
    previous_hash VARCHAR(64) NOT NULL,
    entry_hash CHAR(64) NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, record_id, event_sequence),
    CONSTRAINT fk_repayment_idem_events_record
        FOREIGN KEY (tenant_id, record_id)
        REFERENCES loan_repayment_idempotency_records (tenant_id, id)
);

CREATE OR REPLACE FUNCTION reject_repayment_idempotency_events_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'loan_repayment_idempotency_events is append-only; UPDATE and DELETE are forbidden';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_repayment_idempotency_events_append_only ON loan_repayment_idempotency_events;
CREATE TRIGGER trg_repayment_idempotency_events_append_only
    BEFORE UPDATE OR DELETE ON loan_repayment_idempotency_events
    FOR EACH ROW EXECUTE FUNCTION reject_repayment_idempotency_events_mutation();

CREATE TABLE IF NOT EXISTS loan_repayment_idempotency_outbox (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    record_id UUID NOT NULL,
    loan_id UUID NOT NULL,
    event_type VARCHAR(128) NOT NULL DEFAULT 'evt.ln.loan.repayment-reconciliation-idempotency-recorded.v1',
    payload JSONB NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    CONSTRAINT fk_repayment_idem_outbox_record
        FOREIGN KEY (tenant_id, record_id)
        REFERENCES loan_repayment_idempotency_records (tenant_id, id)
);

ALTER TABLE loan_repayment_idempotency_records ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_idempotency_records FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_idempotency_records_tenant_isolation ON loan_repayment_idempotency_records;
CREATE POLICY loan_repayment_idempotency_records_tenant_isolation
    ON loan_repayment_idempotency_records
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_repayment_idempotency_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_idempotency_events FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_idempotency_events_tenant_isolation ON loan_repayment_idempotency_events;
CREATE POLICY loan_repayment_idempotency_events_tenant_isolation
    ON loan_repayment_idempotency_events
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_repayment_idempotency_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_idempotency_outbox FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_idempotency_outbox_tenant_isolation ON loan_repayment_idempotency_outbox;
CREATE POLICY loan_repayment_idempotency_outbox_tenant_isolation
    ON loan_repayment_idempotency_outbox
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
