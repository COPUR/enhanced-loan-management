-- ELMS-142: LEND BA MVP Iteration - Loan origination, underwriting, disbursement, and servicing choreography
-- Enforces composite (tenant_id, id) primary keys, UNIQUE (tenant_id, origination_idempotency_key),
-- UNIQUE (tenant_id, choreography_id, sequence_number), explicit BIAN status CHECK constraints,
-- exact NUMERIC(19,2) monetary columns, append-only tamper-evident transition trigger,
-- and PostgreSQL 17 ENABLE + FORCE ROW LEVEL SECURITY across all three tables.

CREATE TABLE IF NOT EXISTS loan_choreography_records (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    customer_id UUID NOT NULL,
    origination_idempotency_key VARCHAR(128) NOT NULL,
    origination_payload_fingerprint CHAR(64) NOT NULL,
    principal_amount NUMERIC(19, 2) NOT NULL CHECK (principal_amount > 0),
    currency CHAR(3) NOT NULL,
    term_months INTEGER NOT NULL CHECK (term_months IN (6, 9, 12, 24, 36, 48, 60)),
    credit_score INTEGER NOT NULL CHECK (credit_score BETWEEN 300 AND 850),
    debt_to_income_ratio NUMERIC(6, 4) NOT NULL CHECK (debt_to_income_ratio >= 0),
    total_scheduled_repayment NUMERIC(19, 2) NOT NULL CHECK (total_scheduled_repayment >= principal_amount),
    status VARCHAR(32) NOT NULL CHECK (
        status IN (
            'INITIATED',
            'UNDERWRITING_APPROVED',
            'UNDERWRITING_DECLINED',
            'DISBURSED',
            'SERVICING_ACTIVE',
            'COMPENSATED'
        )
    ),
    disbursement_reference VARCHAR(128),
    decline_or_compensation_reason TEXT,
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    last_sequence_number BIGINT NOT NULL DEFAULT 1 CHECK (last_sequence_number >= 1),
    last_transition_hash VARCHAR(64) NOT NULL DEFAULT 'GENESIS',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, origination_idempotency_key)
);

CREATE TABLE IF NOT EXISTS loan_choreography_transitions (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    choreography_id UUID NOT NULL,
    sequence_number BIGINT NOT NULL CHECK (sequence_number >= 1),
    action VARCHAR(32) NOT NULL CHECK (
        action IN (
            'INITIATE',
            'EVALUATE_UNDERWRITING',
            'EXECUTE_DISBURSEMENT',
            'ACTIVATE_SERVICING',
            'COMPENSATE'
        )
    ),
    from_status VARCHAR(32),
    to_status VARCHAR(32) NOT NULL CHECK (
        to_status IN (
            'INITIATED',
            'UNDERWRITING_APPROVED',
            'UNDERWRITING_DECLINED',
            'DISBURSED',
            'SERVICING_ACTIVE',
            'COMPENSATED'
        )
    ),
    idempotency_key VARCHAR(128) NOT NULL,
    actor_role VARCHAR(64) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    detail TEXT NOT NULL,
    previous_hash VARCHAR(64) NOT NULL,
    entry_hash CHAR(64) NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, choreography_id, sequence_number),
    CONSTRAINT fk_loan_choreography_transitions_record
        FOREIGN KEY (tenant_id, choreography_id)
        REFERENCES loan_choreography_records (tenant_id, id)
);

CREATE OR REPLACE FUNCTION reject_loan_choreography_transitions_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'loan_choreography_transitions is append-only; UPDATE and DELETE are forbidden';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_loan_choreography_transitions_append_only ON loan_choreography_transitions;
CREATE TRIGGER trg_loan_choreography_transitions_append_only
    BEFORE UPDATE OR DELETE ON loan_choreography_transitions
    FOR EACH ROW EXECUTE FUNCTION reject_loan_choreography_transitions_mutation();

CREATE TABLE IF NOT EXISTS loan_choreography_outbox (
    tenant_id UUID NOT NULL,
    id UUID NOT NULL,
    choreography_id UUID NOT NULL,
    event_type VARCHAR(128) NOT NULL DEFAULT 'evt.ln.loan.choreography-transitioned.v1',
    status VARCHAR(32) NOT NULL,
    correlation_id VARCHAR(128) NOT NULL,
    payload JSONB NOT NULL,
    outbox_status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    CONSTRAINT fk_loan_choreography_outbox_record
        FOREIGN KEY (tenant_id, choreography_id)
        REFERENCES loan_choreography_records (tenant_id, id)
);

ALTER TABLE loan_choreography_records ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_choreography_records FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_choreography_records_tenant_isolation ON loan_choreography_records;
CREATE POLICY loan_choreography_records_tenant_isolation
    ON loan_choreography_records
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_choreography_transitions ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_choreography_transitions FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_choreography_transitions_tenant_isolation ON loan_choreography_transitions;
CREATE POLICY loan_choreography_transitions_tenant_isolation
    ON loan_choreography_transitions
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_choreography_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_choreography_outbox FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_choreography_outbox_tenant_isolation ON loan_choreography_outbox;
CREATE POLICY loan_choreography_outbox_tenant_isolation
    ON loan_choreography_outbox
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
