-- ELMS-187: Loan repayment schedule reconciliation and principal-interest balance check input validation under PostgreSQL 17 FORCE RLS
-- Enforces defense-in-depth DB CHECK constraints on UUIDs, idempotency keys, monetary precision/caps,
-- optional principal-interest split sum parity, ISO currencies, payment channels, allow-listed actor roles,
-- correlation IDs, composite (tenant_id, id) keys, UNIQUE (tenant_id, idempotency_key),
-- append-only validation rejection audit log, and fail-closed tenant RLS.

CREATE TABLE IF NOT EXISTS loan_repayment_validated_commands (
    tenant_id UUID NOT NULL CHECK (tenant_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    id UUID NOT NULL,
    loan_id UUID NOT NULL CHECK (loan_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    idempotency_key VARCHAR(128) NOT NULL CHECK (idempotency_key ~ '^[A-Za-z0-9._:-]{8,128}$'),
    payment_amount NUMERIC(19, 2) NOT NULL CHECK (payment_amount > 0 AND payment_amount <= 10000000.00),
    expected_principal_portion NUMERIC(19, 2),
    expected_interest_portion NUMERIC(19, 2),
    currency CHAR(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$' AND currency IN ('AED', 'USD', 'EUR', 'SAR', 'GBP')),
    payment_channel VARCHAR(32) NOT NULL CHECK (payment_channel IN ('DIRECT_DEBIT', 'BANK_TRANSFER', 'CARD_AUTOPAY', 'WALLET_DEBIT', 'BRANCH_CASHIER')),
    actor_role VARCHAR(64) NOT NULL CHECK (actor_role IN ('owner', 'repayment-service', 'lending-operator', 'servicing-officer', 'collections-officer')),
    correlation_id VARCHAR(128) NOT NULL CHECK (correlation_id ~ '^[A-Za-z0-9._:-]{4,128}$'),
    payment_value_date DATE NOT NULL,
    expected_version BIGINT NOT NULL CHECK (expected_version >= 0),
    command_fingerprint CHAR(64) NOT NULL CHECK (command_fingerprint ~ '^[0-9a-f]{64}$'),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key),
    CHECK (
        (expected_principal_portion IS NULL AND expected_interest_portion IS NULL)
        OR (
            expected_principal_portion IS NOT NULL
            AND expected_interest_portion IS NOT NULL
            AND expected_principal_portion >= 0
            AND expected_interest_portion >= 0
            AND expected_principal_portion + expected_interest_portion = payment_amount
        )
    )
);

CREATE TABLE IF NOT EXISTS loan_repayment_validation_rejections (
    tenant_id UUID NOT NULL CHECK (tenant_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    id UUID NOT NULL,
    loan_id UUID,
    idempotency_key VARCHAR(128),
    violation_count INTEGER NOT NULL CHECK (violation_count >= 1),
    violation_codes TEXT NOT NULL CHECK (length(trim(violation_codes)) > 0),
    actor_role VARCHAR(64),
    correlation_id VARCHAR(128),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id)
);

CREATE OR REPLACE FUNCTION reject_repayment_validation_rejection_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'loan_repayment_validation_rejections is append-only; UPDATE and DELETE are forbidden';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_repayment_validation_rejections_append_only ON loan_repayment_validation_rejections;
CREATE TRIGGER trg_repayment_validation_rejections_append_only
    BEFORE UPDATE OR DELETE ON loan_repayment_validation_rejections
    FOR EACH ROW EXECUTE FUNCTION reject_repayment_validation_rejection_mutation();

ALTER TABLE loan_repayment_validated_commands ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_validated_commands FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_validated_commands_tenant_isolation ON loan_repayment_validated_commands;
CREATE POLICY loan_repayment_validated_commands_tenant_isolation
    ON loan_repayment_validated_commands
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE loan_repayment_validation_rejections ENABLE ROW LEVEL SECURITY;
ALTER TABLE loan_repayment_validation_rejections FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS loan_repayment_validation_rejections_tenant_isolation ON loan_repayment_validation_rejections;
CREATE POLICY loan_repayment_validation_rejections_tenant_isolation
    ON loan_repayment_validation_rejections
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
