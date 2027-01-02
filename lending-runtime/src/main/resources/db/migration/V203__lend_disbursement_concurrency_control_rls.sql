-- ELMS-203: Loan disbursement idempotency guard and ledger reconciliation concurrency control
-- under PostgreSQL 17 FORCE RLS.
-- Enforces composite (tenant_id, id) primary keys, per-(tenant_id, loan_id) fencing-token lease guard,
-- lease-state and lease-window CHECK constraints, append-only concurrency contention & execution journal
-- with BEFORE UPDATE OR DELETE rejection trigger, transactional outbox table, and fail-closed tenant RLS.

CREATE TABLE IF NOT EXISTS loan_disbursement_fencing_leases (
    tenant_id UUID NOT NULL CHECK (tenant_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    id UUID NOT NULL,
    loan_id UUID NOT NULL CHECK (loan_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    fencing_token BIGINT NOT NULL CHECK (fencing_token >= 1),
    owner_correlation_id VARCHAR(128) NOT NULL CHECK (length(trim(owner_correlation_id)) > 0),
    lease_state VARCHAR(32) NOT NULL CHECK (lease_state IN ('ACTIVE', 'RELEASED', 'EXPIRED_SUPERSEDED')),
    lease_acquired_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    lease_expires_at TIMESTAMPTZ NOT NULL,
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, loan_id),
    CHECK (lease_expires_at > lease_acquired_at)
);

CREATE TABLE IF NOT EXISTS loan_disbursement_concurrency_journal (
    tenant_id UUID NOT NULL CHECK (tenant_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    id UUID NOT NULL,
    loan_id UUID NOT NULL CHECK (loan_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    idempotency_key VARCHAR(128) NOT NULL CHECK (length(trim(idempotency_key)) > 0),
    outcome_code VARCHAR(64) NOT NULL CHECK (outcome_code IN (
        'EXECUTED_PRIMARY',
        'REPLAYED_IDEMPOTENT',
        'LEASE_TAKEN_OVER',
        'IDEMPOTENCY_PAYLOAD_CONFLICT',
        'ALREADY_DISBURSED_DIFFERENT_KEY',
        'STALE_OPTIMISTIC_VERSION',
        'STALE_FENCING_TOKEN',
        'LEASE_ACQUISITION_TIMEOUT',
        'TENANT_CONCURRENCY_QUOTA_EXCEEDED',
        'CROSS_TENANT_ACCESS_DENIED',
        'PRINCIPAL_AMOUNT_MISMATCH',
        'CURRENCY_MISMATCH'
    )),
    fencing_token BIGINT NOT NULL CHECK (fencing_token >= 0),
    expected_version BIGINT NOT NULL CHECK (expected_version >= 0),
    observed_version BIGINT NOT NULL CHECK (observed_version >= -1),
    principal_amount NUMERIC(19, 2) NOT NULL CHECK (principal_amount > 0),
    currency CHAR(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    actor_role VARCHAR(64) NOT NULL CHECK (length(trim(actor_role)) > 0),
    correlation_id VARCHAR(128) NOT NULL CHECK (length(trim(correlation_id)) > 0),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id)
);

CREATE TABLE IF NOT EXISTS loan_disbursement_concurrency_outbox (
    tenant_id UUID NOT NULL CHECK (tenant_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    id UUID NOT NULL,
    loan_id UUID NOT NULL CHECK (loan_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    disbursement_id UUID NOT NULL CHECK (disbursement_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    idempotency_key VARCHAR(128) NOT NULL CHECK (length(trim(idempotency_key)) > 0),
    fencing_token BIGINT NOT NULL CHECK (fencing_token >= 1),
    outcome_code VARCHAR(32) NOT NULL CHECK (outcome_code IN ('EXECUTED_PRIMARY', 'REPLAYED_IDEMPOTENT')),
    principal_amount NUMERIC(19, 2) NOT NULL CHECK (principal_amount > 0),
    currency CHAR(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    event_type VARCHAR(128) NOT NULL CHECK (event_type = 'evt.ln.loan.disbursement-concurrency-committed.v1'),
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'PUBLISHED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key, fencing_token)
);

CREATE OR REPLACE FUNCTION reject_disbursement_concurrency_journal_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'loan_disbursement_concurrency_journal is append-only; UPDATE and DELETE are forbidden';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_disb_concurrency_journal_append_only ON loan_disbursement_concurrency_journal;
CREATE TRIGGER trg_disb_concurrency_journal_append_only
    BEFORE UPDATE OR DELETE ON loan_disbursement_concurrency_journal
    FOR EACH ROW EXECUTE FUNCTION reject_disbursement_concurrency_journal_mutation();

ALTER TABLE loan_disbursement_fencing_leases ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_disbursement_fencing_leases FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_disb_fencing_leases_tenant_isolation ON loan_disbursement_fencing_leases;
CREATE POLICY loan_disb_fencing_leases_tenant_isolation
    ON loan_disbursement_fencing_leases
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_disbursement_concurrency_journal ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_disbursement_concurrency_journal FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_disb_concurrency_journal_tenant_isolation ON loan_disbursement_concurrency_journal;
CREATE POLICY loan_disb_concurrency_journal_tenant_isolation
    ON loan_disbursement_concurrency_journal
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_disbursement_concurrency_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_disbursement_concurrency_outbox FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_disb_concurrency_outbox_tenant_isolation ON loan_disbursement_concurrency_outbox;
CREATE POLICY loan_disb_concurrency_outbox_tenant_isolation
    ON loan_disbursement_concurrency_outbox
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
