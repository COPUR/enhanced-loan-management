-- ELMS-189: Loan repayment schedule reconciliation and principal-interest balance check concurrency under PostgreSQL 17 FORCE RLS
-- Enforces composite (tenant_id, id) primary keys, UNIQUE (tenant_id, idempotency_key),
-- UNIQUE (tenant_id, loan_id, sequence_number), explicit concurrency status/event CHECK constraints,
-- append-only tamper-evident event trigger, and fail-closed tenant RLS across all three tables.

CREATE TABLE IF NOT EXISTS loan_repayment_concurrency_records (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    payload_fingerprint CHAR(64) NOT NULL,
    repayment_id UUID NOT NULL,
    status VARCHAR(32) NOT NULL CHECK (status IN ('COMMITTED', 'REPLAYED', 'CONFLICT_REJECTED', 'OVERPAYMENT_REJECTED', 'LOCK_TIMEOUT')),
    version_retries_used INTEGER NOT NULL DEFAULT 0 CHECK (version_retries_used >= 0),
    ledger_version BIGINT NOT NULL CHECK (ledger_version >= 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS loan_repayment_concurrency_events (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    sequence_number BIGINT NOT NULL CHECK (sequence_number >= 1),
    event_type VARCHAR(32) NOT NULL CHECK (event_type IN ('COMMITTED', 'REPLAYED', 'VERSION_CONFLICT', 'IDEMPOTENCY_CONFLICT', 'OVERPAYMENT_REJECTED', 'LOCK_TIMEOUT')),
    idempotency_key VARCHAR(128) NOT NULL,
    observed_version BIGINT NOT NULL CHECK (observed_version >= 0),
    version_retries_used INTEGER NOT NULL DEFAULT 0 CHECK (version_retries_used >= 0),
    detail TEXT NOT NULL DEFAULT '',
    previous_hash VARCHAR(64) NOT NULL,
    entry_hash CHAR(64) NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, loan_id, sequence_number)
);

CREATE OR REPLACE FUNCTION reject_repayment_concurrency_events_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'loan_repayment_concurrency_events is append-only; UPDATE and DELETE are forbidden';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_repayment_concurrency_events_append_only ON loan_repayment_concurrency_events;
CREATE TRIGGER trg_repayment_concurrency_events_append_only
    BEFORE UPDATE OR DELETE ON loan_repayment_concurrency_events
    FOR EACH ROW EXECUTE FUNCTION reject_repayment_concurrency_events_mutation();

CREATE TABLE IF NOT EXISTS loan_repayment_concurrency_outbox (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    concurrency_id UUID NOT NULL,
    loan_id UUID NOT NULL,
    event_type VARCHAR(128) NOT NULL DEFAULT 'evt.ln.loan.repayment-reconciliation-concurrency-recorded.v1',
    payload JSONB NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    CONSTRAINT fk_repayment_concurrency_outbox_record
        FOREIGN KEY (tenant_id, concurrency_id)
        REFERENCES loan_repayment_concurrency_records (tenant_id, id)
);

ALTER TABLE loan_repayment_concurrency_records ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_concurrency_records FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_concurrency_records_tenant_isolation ON loan_repayment_concurrency_records;
CREATE POLICY loan_repayment_concurrency_records_tenant_isolation
    ON loan_repayment_concurrency_records
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_repayment_concurrency_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_concurrency_events FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_concurrency_events_tenant_isolation ON loan_repayment_concurrency_events;
CREATE POLICY loan_repayment_concurrency_events_tenant_isolation
    ON loan_repayment_concurrency_events
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_repayment_concurrency_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_concurrency_outbox FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_concurrency_outbox_tenant_isolation ON loan_repayment_concurrency_outbox;
CREATE POLICY loan_repayment_concurrency_outbox_tenant_isolation
    ON loan_repayment_concurrency_outbox
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
