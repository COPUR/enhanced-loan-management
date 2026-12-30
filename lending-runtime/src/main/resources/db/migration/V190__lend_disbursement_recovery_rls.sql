-- ELMS-190: Loan disbursement idempotency guard and ledger reconciliation recovery under PostgreSQL 17 FORCE RLS
-- Enforces composite (tenant_id, id) keys, UNIQUE (tenant_id, idempotency_key), UNIQUE (tenant_id, recovery_id, attempt_number),
-- explicit recovery status CHECK constraints, append-only tamper-evident attempt trail trigger, optimistic locking,
-- and fail-closed tenant RLS across all four tables.

CREATE TABLE IF NOT EXISTS loan_disbursement_recovery_records (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    loan_id UUID NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    payload_fingerprint CHAR(64) NOT NULL,
    principal_amount NUMERIC(19, 2) NOT NULL CHECK (principal_amount > 0),
    currency CHAR(3) NOT NULL,
    status VARCHAR(32) NOT NULL CHECK (status IN ('PENDING_RETRY', 'RECOVERED', 'DEAD_LETTERED', 'COMPENSATED')),
    attempts_used INTEGER NOT NULL CHECK (attempts_used >= 1),
    downstream_reference VARCHAR(128),
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    last_attempt_hash VARCHAR(64) NOT NULL DEFAULT 'GENESIS',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS loan_disbursement_recovery_attempts (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    recovery_id UUID NOT NULL,
    loan_id UUID NOT NULL,
    attempt_number INTEGER NOT NULL CHECK (attempt_number >= 1),
    outcome VARCHAR(32) NOT NULL CHECK (outcome IN ('TRANSIENT_FAILURE', 'PERMANENT_FAILURE', 'CIRCUIT_OPEN_REJECTED', 'SUCCEEDED', 'COMPENSATED')),
    error_code VARCHAR(64) NOT NULL DEFAULT '',
    backoff_millis BIGINT NOT NULL DEFAULT 0 CHECK (backoff_millis >= 0),
    previous_hash VARCHAR(64) NOT NULL,
    entry_hash CHAR(64) NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, recovery_id, attempt_number),
    CONSTRAINT fk_disbursement_recovery_attempts_record
        FOREIGN KEY (tenant_id, recovery_id)
        REFERENCES loan_disbursement_recovery_records (tenant_id, id)
);

CREATE OR REPLACE FUNCTION reject_disbursement_recovery_attempts_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'loan_disbursement_recovery_attempts is append-only; UPDATE and DELETE are forbidden';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_disbursement_recovery_attempts_append_only ON loan_disbursement_recovery_attempts;
CREATE TRIGGER trg_disbursement_recovery_attempts_append_only
    BEFORE UPDATE OR DELETE ON loan_disbursement_recovery_attempts
    FOR EACH ROW EXECUTE FUNCTION reject_disbursement_recovery_attempts_mutation();

CREATE TABLE IF NOT EXISTS loan_disbursement_recovery_dead_letter (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    recovery_id UUID NOT NULL,
    loan_id UUID NOT NULL,
    status VARCHAR(32) NOT NULL CHECK (status IN ('DEAD_LETTERED', 'RECOVERED', 'COMPENSATED')),
    attempts_used INTEGER NOT NULL CHECK (attempts_used >= 1),
    last_error_code VARCHAR(64) NOT NULL DEFAULT '',
    failure_reason TEXT NOT NULL,
    downstream_reference VARCHAR(128),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, recovery_id),
    CONSTRAINT fk_disbursement_recovery_dlq_record
        FOREIGN KEY (tenant_id, recovery_id)
        REFERENCES loan_disbursement_recovery_records (tenant_id, id)
);

CREATE TABLE IF NOT EXISTS loan_disbursement_recovery_outbox (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    recovery_id UUID NOT NULL,
    loan_id UUID NOT NULL,
    event_type VARCHAR(128) NOT NULL DEFAULT 'evt.ln.loan.disbursement-recovery-recorded.v1',
    payload JSONB NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    CONSTRAINT fk_disbursement_recovery_outbox_record
        FOREIGN KEY (tenant_id, recovery_id)
        REFERENCES loan_disbursement_recovery_records (tenant_id, id)
);

ALTER TABLE loan_disbursement_recovery_records ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_disbursement_recovery_records FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_disbursement_recovery_records_tenant_isolation ON loan_disbursement_recovery_records;
CREATE POLICY loan_disbursement_recovery_records_tenant_isolation
    ON loan_disbursement_recovery_records
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_disbursement_recovery_attempts ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_disbursement_recovery_attempts FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_disbursement_recovery_attempts_tenant_isolation ON loan_disbursement_recovery_attempts;
CREATE POLICY loan_disbursement_recovery_attempts_tenant_isolation
    ON loan_disbursement_recovery_attempts
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_disbursement_recovery_dead_letter ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_disbursement_recovery_dead_letter FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_disbursement_recovery_dlq_tenant_isolation ON loan_disbursement_recovery_dead_letter;
CREATE POLICY loan_disbursement_recovery_dlq_tenant_isolation
    ON loan_disbursement_recovery_dead_letter
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_disbursement_recovery_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_disbursement_recovery_outbox FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_disbursement_recovery_outbox_tenant_isolation ON loan_disbursement_recovery_outbox;
CREATE POLICY loan_disbursement_recovery_outbox_tenant_isolation
    ON loan_disbursement_recovery_outbox
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
