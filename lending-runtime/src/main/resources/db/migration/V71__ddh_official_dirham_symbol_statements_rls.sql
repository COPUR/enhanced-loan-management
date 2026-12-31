-- ELMS-71: [DDH] Official Dirham symbol support in wallets, statements and APIs under PostgreSQL 17 FORCE RLS
-- Enforces strict ISO 4217 AED currency CHECK constraints across persisted statements, audit entries, and outbox
-- payloads alongside validated CBUAE physical/digital Dirham forms and client symbol capability negotiation,
-- composite (tenant_id, id) primary keys, UNIQUE (tenant_id, idempotency_key), append-only audit trigger, and FORCE RLS.

CREATE TABLE IF NOT EXISTS ddh_dirham_statements (
    tenant_id UUID NOT NULL CHECK (tenant_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    id UUID NOT NULL,
    holder_id UUID NOT NULL CHECK (holder_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    wallet_id UUID NOT NULL CHECK (wallet_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    statement_period CHAR(7) NOT NULL CHECK (statement_period ~ '^20[0-9]{2}-(0[1-9]|1[0-2])$'),
    currency CHAR(3) NOT NULL CHECK (currency = 'AED'),
    dirham_form VARCHAR(16) NOT NULL CHECK (dirham_form IN ('PHYSICAL', 'DIGITAL')),
    client_capability VARCHAR(24) NOT NULL CHECK (client_capability IN (
        'UNICODE_U20C3',
        'VECTOR_SVG_BADGE',
        'LEGACY_FALLBACK',
        'ARABIC_FALLBACK'
    )),
    opening_balance NUMERIC(19, 2) NOT NULL CHECK (opening_balance >= 0.00),
    closing_balance NUMERIC(19, 2) NOT NULL CHECK (closing_balance >= 0.00),
    line_count INT NOT NULL CHECK (line_count BETWEEN 1 AND 1000),
    status VARCHAR(24) NOT NULL CHECK (status IN ('INITIATED', 'BOOKED', 'SETTLED', 'REVERSED')),
    version BIGINT NOT NULL CHECK (version >= 0),
    issued_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id)
);

CREATE INDEX IF NOT EXISTS idx_ddh_dirham_statements_tenant_holder
    ON ddh_dirham_statements (tenant_id, holder_id, issued_at);

CREATE TABLE IF NOT EXISTS ddh_dirham_statement_idempotency (
    tenant_id UUID NOT NULL CHECK (tenant_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    id UUID NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL CHECK (idempotency_key ~ '^[A-Za-z0-9._:-]{4,128}$'),
    command_fingerprint CHAR(64) NOT NULL CHECK (command_fingerprint ~ '^[0-9a-f]{64}$'),
    statement_id UUID NOT NULL,
    holder_id UUID NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS ddh_dirham_statement_audit_entries (
    tenant_id UUID NOT NULL CHECK (tenant_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    id UUID NOT NULL,
    holder_id UUID NOT NULL CHECK (holder_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    statement_id UUID NOT NULL CHECK (statement_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    sequence_number BIGINT NOT NULL CHECK (sequence_number >= 1),
    action VARCHAR(32) NOT NULL CHECK (action IN (
        'INITIATE_STATEMENT',
        'EXECUTE_RENDER',
        'CONTROL_VOID',
        'RETRIEVE_DISPLAY'
    )),
    from_status VARCHAR(24) NOT NULL CHECK (from_status IN ('INITIATED', 'BOOKED', 'SETTLED', 'REVERSED')),
    to_status VARCHAR(24) NOT NULL CHECK (to_status IN ('INITIATED', 'BOOKED', 'SETTLED', 'REVERSED')),
    closing_balance NUMERIC(19, 2) NOT NULL CHECK (closing_balance >= 0.00),
    currency CHAR(3) NOT NULL CHECK (currency = 'AED'),
    dirham_form VARCHAR(16) NOT NULL CHECK (dirham_form IN ('PHYSICAL', 'DIGITAL')),
    client_capability VARCHAR(24) NOT NULL CHECK (client_capability IN (
        'UNICODE_U20C3',
        'VECTOR_SVG_BADGE',
        'LEGACY_FALLBACK',
        'ARABIC_FALLBACK'
    )),
    actor_role VARCHAR(64) NOT NULL CHECK (length(trim(actor_role)) > 0),
    correlation_id VARCHAR(128) NOT NULL CHECK (correlation_id ~ '^[A-Za-z0-9._:-]{4,128}$'),
    previous_hash CHAR(64) NOT NULL CHECK (previous_hash ~ '^[0-9a-f]{64}$'),
    entry_hash CHAR(64) NOT NULL CHECK (entry_hash ~ '^[0-9a-f]{64}$'),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, holder_id, sequence_number)
);

CREATE TABLE IF NOT EXISTS ddh_dirham_statement_outbox (
    tenant_id UUID NOT NULL CHECK (tenant_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    id UUID NOT NULL,
    holder_id UUID NOT NULL,
    statement_id UUID NOT NULL,
    event_type VARCHAR(128) NOT NULL CHECK (event_type = 'evt.ddh.symbol-statement.transitioned.v1'),
    payload_json TEXT NOT NULL CHECK (length(trim(payload_json)) > 0),
    correlation_id VARCHAR(128) NOT NULL CHECK (correlation_id ~ '^[A-Za-z0-9._:-]{4,128}$'),
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id)
);

CREATE OR REPLACE FUNCTION reject_ddh_dirham_statement_audit_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'ddh_dirham_statement_audit_entries is append-only; UPDATE and DELETE are forbidden';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_ddh_dirham_statement_audit_append_only ON ddh_dirham_statement_audit_entries;
CREATE TRIGGER trg_ddh_dirham_statement_audit_append_only
    BEFORE UPDATE OR DELETE ON ddh_dirham_statement_audit_entries
    FOR EACH ROW EXECUTE FUNCTION reject_ddh_dirham_statement_audit_mutation();

ALTER TABLE ddh_dirham_statements ENABLE ROW LEVEL SECURITY;
ALTER TABLE ddh_dirham_statements FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS ddh_dirham_statements_tenant_isolation ON ddh_dirham_statements;
CREATE POLICY ddh_dirham_statements_tenant_isolation
    ON ddh_dirham_statements
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE ddh_dirham_statement_idempotency ENABLE ROW LEVEL SECURITY;
ALTER TABLE ddh_dirham_statement_idempotency FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS ddh_dirham_statement_idempotency_tenant_isolation ON ddh_dirham_statement_idempotency;
CREATE POLICY ddh_dirham_statement_idempotency_tenant_isolation
    ON ddh_dirham_statement_idempotency
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE ddh_dirham_statement_audit_entries ENABLE ROW LEVEL SECURITY;
ALTER TABLE ddh_dirham_statement_audit_entries FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS ddh_dirham_statement_audit_tenant_isolation ON ddh_dirham_statement_audit_entries;
CREATE POLICY ddh_dirham_statement_audit_tenant_isolation
    ON ddh_dirham_statement_audit_entries
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE ddh_dirham_statement_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE ddh_dirham_statement_outbox FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS ddh_dirham_statement_outbox_tenant_isolation ON ddh_dirham_statement_outbox;
CREATE POLICY ddh_dirham_statement_outbox_tenant_isolation
    ON ddh_dirham_statement_outbox
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
