-- ELMS-204: Loan repayment schedule reconciliation and principal-interest balance check concurrency under PostgreSQL 17 FORCE RLS
-- Enforces composite (tenant_id, id) primary keys, per-(tenant_id, loan_id) fencing-token lease guard,
-- exact non-negative monetary balance conservation CHECK constraints, append-only concurrency contention audit trail
-- with BEFORE UPDATE OR DELETE rejection trigger, transactional outbox table, and fail-closed tenant FORCE RLS.

CREATE TABLE IF NOT EXISTS loan_repayment_concurrency_leases (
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

CREATE TABLE IF NOT EXISTS loan_repayment_concurrency_events (
    tenant_id UUID NOT NULL CHECK (tenant_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    id UUID NOT NULL,
    loan_id UUID NOT NULL CHECK (loan_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    idempotency_key VARCHAR(128) NOT NULL CHECK (length(trim(idempotency_key)) > 0),
    outcome_code VARCHAR(64) NOT NULL CHECK (outcome_code IN (
        'EXECUTED_PRIMARY',
        'REPLAYED_IDEMPOTENT',
        'IDEMPOTENCY_PAYLOAD_CONFLICT',
        'STALE_OPTIMISTIC_VERSION',
        'OVERPAYMENT_EXCEEDS_PAYOFF',
        'PRE_REPAYMENT_BALANCE_DRIFT',
        'LOAN_ALREADY_PAID_OFF',
        'TENANT_CONCURRENCY_QUOTA_EXCEEDED',
        'LOCK_ACQUISITION_TIMEOUT',
        'CROSS_TENANT_ACCESS_DENIED',
        'CURRENCY_MISMATCH',
        'DISALLOWED_ACTOR_ROLE'
    )),
    fencing_token BIGINT NOT NULL CHECK (fencing_token >= 0),
    expected_version BIGINT NOT NULL CHECK (expected_version >= 0),
    observed_version BIGINT NOT NULL CHECK (observed_version >= -1),
    payment_amount NUMERIC(19, 2) NOT NULL CHECK (payment_amount > 0),
    principal_applied NUMERIC(19, 2) NOT NULL CHECK (principal_applied >= 0),
    interest_applied NUMERIC(19, 2) NOT NULL CHECK (interest_applied >= 0),
    remaining_principal_after NUMERIC(19, 2) NOT NULL CHECK (remaining_principal_after >= 0),
    remaining_interest_after NUMERIC(19, 2) NOT NULL CHECK (remaining_interest_after >= 0),
    actor_role VARCHAR(64) NOT NULL CHECK (length(trim(actor_role)) > 0),
    correlation_id VARCHAR(128) NOT NULL CHECK (length(trim(correlation_id)) > 0),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    CHECK (principal_applied + interest_applied <= payment_amount)
);

CREATE TABLE IF NOT EXISTS loan_repayment_concurrency_outbox (
    tenant_id UUID NOT NULL CHECK (tenant_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    id UUID NOT NULL,
    loan_id UUID NOT NULL CHECK (loan_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    repayment_id UUID NOT NULL CHECK (repayment_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    idempotency_key VARCHAR(128) NOT NULL CHECK (length(trim(idempotency_key)) > 0),
    event_type VARCHAR(128) NOT NULL CHECK (event_type = 'evt.ln.loan.repayment-reconciliation-concurrency-recorded.v1'),
    outcome_code VARCHAR(64) NOT NULL CHECK (outcome_code IN ('EXECUTED_PRIMARY', 'REPLAYED_IDEMPOTENT')),
    fencing_token BIGINT NOT NULL CHECK (fencing_token >= 1),
    ledger_version BIGINT NOT NULL CHECK (ledger_version >= 0),
    principal_applied NUMERIC(19, 2) NOT NULL CHECK (principal_applied >= 0),
    interest_applied NUMERIC(19, 2) NOT NULL CHECK (interest_applied >= 0),
    remaining_principal_after NUMERIC(19, 2) NOT NULL CHECK (remaining_principal_after >= 0),
    remaining_interest_after NUMERIC(19, 2) NOT NULL CHECK (remaining_interest_after >= 0),
    correlation_id VARCHAR(128) NOT NULL CHECK (length(trim(correlation_id)) > 0),
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id)
);

CREATE OR REPLACE FUNCTION reject_repayment_concurrency_event_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'loan_repayment_concurrency_events is append-only; UPDATE and DELETE are forbidden';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_repayment_concurrency_events_append_only ON loan_repayment_concurrency_events;
CREATE TRIGGER trg_repayment_concurrency_events_append_only
    BEFORE UPDATE OR DELETE ON loan_repayment_concurrency_events
    FOR EACH ROW EXECUTE FUNCTION reject_repayment_concurrency_event_mutation();

ALTER TABLE loan_repayment_concurrency_leases ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_concurrency_leases FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_concurrency_leases_tenant_isolation ON loan_repayment_concurrency_leases;
CREATE POLICY loan_repayment_concurrency_leases_tenant_isolation
    ON loan_repayment_concurrency_leases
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
