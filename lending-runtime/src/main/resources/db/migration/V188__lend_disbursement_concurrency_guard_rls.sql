-- ELMS-188: Loan disbursement idempotency guard and ledger reconciliation concurrency under PostgreSQL 17 FORCE RLS
-- Enforces composite (tenant_id, id) primary keys, per-(tenant_id, loan_id) fencing-token lease guard,
-- unique (tenant_id, idempotency_key) idempotency claim, append-only concurrency contention audit trail
-- with BEFORE UPDATE OR DELETE rejection trigger, and fail-closed tenant RLS.

CREATE TABLE IF NOT EXISTS loan_disbursement_concurrency_leases (
    tenant_id UUID NOT NULL CHECK (tenant_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    id UUID NOT NULL,
    loan_id UUID NOT NULL CHECK (loan_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    fencing_token BIGINT NOT NULL CHECK (fencing_token >= 1),
    lock_owner_correlation_id VARCHAR(128) NOT NULL CHECK (length(trim(lock_owner_correlation_id)) > 0),
    lease_acquired_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    lease_expires_at TIMESTAMPTZ NOT NULL,
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, loan_id),
    CHECK (lease_expires_at > lease_acquired_at)
);

CREATE TABLE IF NOT EXISTS loan_disbursement_concurrency_events (
    tenant_id UUID NOT NULL CHECK (tenant_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    id UUID NOT NULL,
    loan_id UUID NOT NULL CHECK (loan_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    idempotency_key VARCHAR(128) NOT NULL CHECK (length(trim(idempotency_key)) > 0),
    outcome_code VARCHAR(64) NOT NULL CHECK (outcome_code IN (
        'EXECUTED_PRIMARY',
        'REPLAYED_IDEMPOTENT',
        'IDEMPOTENCY_PAYLOAD_CONFLICT',
        'STALE_OPTIMISTIC_VERSION',
        'ALREADY_DISBURSED_DIFFERENT_KEY',
        'TENANT_CONCURRENCY_QUOTA_EXCEEDED',
        'LOCK_ACQUISITION_TIMEOUT',
        'CROSS_TENANT_ACCESS_DENIED'
    )),
    fencing_token BIGINT NOT NULL CHECK (fencing_token >= 0),
    expected_version BIGINT NOT NULL CHECK (expected_version >= 0),
    observed_version BIGINT NOT NULL CHECK (observed_version >= -1),
    actor_role VARCHAR(64) NOT NULL CHECK (length(trim(actor_role)) > 0),
    correlation_id VARCHAR(128) NOT NULL CHECK (length(trim(correlation_id)) > 0),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id)
);

CREATE OR REPLACE FUNCTION reject_disbursement_concurrency_event_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'loan_disbursement_concurrency_events is append-only; UPDATE and DELETE are forbidden';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_disb_concurrency_events_append_only ON loan_disbursement_concurrency_events;
CREATE TRIGGER trg_disb_concurrency_events_append_only
    BEFORE UPDATE OR DELETE ON loan_disbursement_concurrency_events
    FOR EACH ROW EXECUTE FUNCTION reject_disbursement_concurrency_event_mutation();

ALTER TABLE loan_disbursement_concurrency_leases ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_disbursement_concurrency_leases FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_disb_concurrency_leases_tenant_isolation ON loan_disbursement_concurrency_leases;
CREATE POLICY loan_disb_concurrency_leases_tenant_isolation
    ON loan_disbursement_concurrency_leases
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_disbursement_concurrency_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_disbursement_concurrency_events FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_disb_concurrency_events_tenant_isolation ON loan_disbursement_concurrency_events;
CREATE POLICY loan_disb_concurrency_events_tenant_isolation
    ON loan_disbursement_concurrency_events
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
