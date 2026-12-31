-- ELMS-70: [DDH] Multiple wallets per user and holder access restrictions under PostgreSQL 17 FORCE RLS
-- Enforces CBUAE two-tier Digital Dirham holder type eligibility CHECK constraints, collective holding limit
-- tracking across multiple wallets per holder, composite (tenant_id, id) primary keys, UNIQUE (tenant_id, idempotency_key),
-- SHA-256 hash-chained append-only holder audit entries, transactional outbox, and fail-closed tenant RLS.

CREATE TABLE IF NOT EXISTS ddh_holder_wallets (
    tenant_id UUID NOT NULL CHECK (tenant_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    id UUID NOT NULL,
    holder_id UUID NOT NULL CHECK (holder_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    holder_type VARCHAR(32) NOT NULL CHECK (holder_type IN (
        'RESIDENT_INDIVIDUAL',
        'UAE_CORPORATE',
        'TOURIST_VISITOR',
        'GOVERNMENT_ENTITY'
    )),
    intermediary_code VARCHAR(48) NOT NULL CHECK (intermediary_code ~ '^[A-Z0-9_-]{3,48}$'),
    wallet_label VARCHAR(80) NOT NULL CHECK (length(trim(wallet_label)) BETWEEN 2 AND 80),
    currency CHAR(3) NOT NULL CHECK (currency = 'AED'),
    balance NUMERIC(19, 2) NOT NULL CHECK (balance >= 0.00 AND balance <= 10000000.00),
    status VARCHAR(24) NOT NULL CHECK (status IN ('INITIATED', 'BOOKED', 'SETTLED', 'REVERSED')),
    version BIGINT NOT NULL CHECK (version >= 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id)
);

CREATE INDEX IF NOT EXISTS idx_ddh_holder_wallets_tenant_holder
    ON ddh_holder_wallets (tenant_id, holder_id);

CREATE TABLE IF NOT EXISTS ddh_multi_wallet_idempotency (
    tenant_id UUID NOT NULL CHECK (tenant_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    id UUID NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL CHECK (idempotency_key ~ '^[A-Za-z0-9._:-]{4,128}$'),
    command_fingerprint CHAR(64) NOT NULL CHECK (command_fingerprint ~ '^[0-9a-f]{64}$'),
    wallet_id UUID NOT NULL,
    holder_id UUID NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, idempotency_key)
);

CREATE TABLE IF NOT EXISTS ddh_wallet_audit_entries (
    tenant_id UUID NOT NULL CHECK (tenant_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    id UUID NOT NULL,
    holder_id UUID NOT NULL CHECK (holder_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    wallet_id UUID NOT NULL CHECK (wallet_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    sequence_number BIGINT NOT NULL CHECK (sequence_number >= 1),
    action VARCHAR(32) NOT NULL CHECK (action IN (
        'INITIATE_OPEN',
        'EXECUTE_CREDIT',
        'CONTROL_REVERSE',
        'RETRIEVE_LIMIT_CHECK'
    )),
    from_status VARCHAR(24) NOT NULL CHECK (from_status IN ('INITIATED', 'BOOKED', 'SETTLED', 'REVERSED')),
    to_status VARCHAR(24) NOT NULL CHECK (to_status IN ('INITIATED', 'BOOKED', 'SETTLED', 'REVERSED')),
    delta_amount NUMERIC(19, 2) NOT NULL,
    collective_balance_after NUMERIC(19, 2) NOT NULL CHECK (collective_balance_after >= 0.00),
    actor_role VARCHAR(64) NOT NULL CHECK (length(trim(actor_role)) > 0),
    correlation_id VARCHAR(128) NOT NULL CHECK (correlation_id ~ '^[A-Za-z0-9._:-]{4,128}$'),
    previous_hash CHAR(64) NOT NULL CHECK (previous_hash ~ '^[0-9a-f]{64}$'),
    entry_hash CHAR(64) NOT NULL CHECK (entry_hash ~ '^[0-9a-f]{64}$'),
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    UNIQUE (tenant_id, holder_id, sequence_number)
);

CREATE TABLE IF NOT EXISTS ddh_multi_wallet_outbox (
    tenant_id UUID NOT NULL CHECK (tenant_id <> '00000000-0000-0000-0000-000000000000'::uuid),
    id UUID NOT NULL,
    holder_id UUID NOT NULL,
    wallet_id UUID NOT NULL,
    event_type VARCHAR(128) NOT NULL CHECK (event_type = 'evt.ddh.multi-wallet.transitioned.v1'),
    payload_json TEXT NOT NULL CHECK (length(trim(payload_json)) > 0),
    correlation_id VARCHAR(128) NOT NULL CHECK (correlation_id ~ '^[A-Za-z0-9._:-]{4,128}$'),
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id)
);

CREATE OR REPLACE FUNCTION reject_ddh_wallet_audit_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'ddh_wallet_audit_entries is append-only; UPDATE and DELETE are forbidden';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_ddh_wallet_audit_entries_append_only ON ddh_wallet_audit_entries;
CREATE TRIGGER trg_ddh_wallet_audit_entries_append_only
    BEFORE UPDATE OR DELETE ON ddh_wallet_audit_entries
    FOR EACH ROW EXECUTE FUNCTION reject_ddh_wallet_audit_mutation();

ALTER TABLE ddh_holder_wallets ENABLE ROW LEVEL SECURITY;
ALTER TABLE ddh_holder_wallets FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS ddh_holder_wallets_tenant_isolation ON ddh_holder_wallets;
CREATE POLICY ddh_holder_wallets_tenant_isolation
    ON ddh_holder_wallets
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE ddh_multi_wallet_idempotency ENABLE ROW LEVEL SECURITY;
ALTER TABLE ddh_multi_wallet_idempotency FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS ddh_multi_wallet_idempotency_tenant_isolation ON ddh_multi_wallet_idempotency;
CREATE POLICY ddh_multi_wallet_idempotency_tenant_isolation
    ON ddh_multi_wallet_idempotency
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE ddh_wallet_audit_entries ENABLE ROW LEVEL SECURITY;
ALTER TABLE ddh_wallet_audit_entries FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS ddh_wallet_audit_entries_tenant_isolation ON ddh_wallet_audit_entries;
CREATE POLICY ddh_wallet_audit_entries_tenant_isolation
    ON ddh_wallet_audit_entries
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE ddh_multi_wallet_outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE ddh_multi_wallet_outbox FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS ddh_multi_wallet_outbox_tenant_isolation ON ddh_multi_wallet_outbox;
CREATE POLICY ddh_multi_wallet_outbox_tenant_isolation
    ON ddh_multi_wallet_outbox
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
