-- ELMS-132: RULE-DB-14 (NOSUPERUSER/NOBYPASSRLS, composite (tenant_id, id) PK/FK, ENABLE+FORCE RLS, fail-closed policies) & RULE-SEC-10 (pgAudit)

CREATE EXTENSION IF NOT EXISTS pgaudit;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lend_migration_owner') THEN
        CREATE ROLE lend_migration_owner NOLOGIN NOSUPERUSER NOBYPASSRLS;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'lend_runtime_dml') THEN
        CREATE ROLE lend_runtime_dml LOGIN NOSUPERUSER NOBYPASSRLS;
    END IF;
END $$;

CREATE TABLE IF NOT EXISTS lend_tenant_memberships (
    tenant_id UUID NOT NULL,
    id VARCHAR(128) NOT NULL,
    provider VARCHAR(64) NOT NULL,
    subject_id VARCHAR(128) NOT NULL,
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id)
);

CREATE TABLE IF NOT EXISTS lend_compliance_audit_events (
    tenant_id UUID NOT NULL,
    id VARCHAR(64) NOT NULL,
    membership_id VARCHAR(128) NOT NULL,
    actor_subject VARCHAR(128) NOT NULL,
    action VARCHAR(64) NOT NULL,
    resource_ref VARCHAR(128) NOT NULL,
    outcome VARCHAR(32) NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (tenant_id, id),
    CONSTRAINT fk_lend_audit_membership
        FOREIGN KEY (tenant_id, membership_id)
        REFERENCES lend_tenant_memberships (tenant_id, id)
);

ALTER TABLE lend_tenant_memberships ENABLE ROW LEVEL SECURITY;
ALTER TABLE lend_tenant_memberships FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS lend_tenant_memberships_isolation ON lend_tenant_memberships;
CREATE POLICY lend_tenant_memberships_isolation ON lend_tenant_memberships
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);

ALTER TABLE lend_compliance_audit_events ENABLE ROW LEVEL SECURITY;
ALTER TABLE lend_compliance_audit_events FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS lend_compliance_audit_isolation ON lend_compliance_audit_events;
CREATE POLICY lend_compliance_audit_isolation ON lend_compliance_audit_events
    USING (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.current_tenant', true), '')::uuid);
