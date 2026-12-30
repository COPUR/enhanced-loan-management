# Card: ELMS-132 | FeatureSetId: ELMS-FS-22 | FeatureId: ELMS-F22
@lend @UC-ELMS-22 @adm-g
Feature: Enhanced loan management golden principles additions
  As the lending security architect
  I want tenant fail-closed auth, FORCE RLS, PgBouncer transaction pooling, TLS verify-full, and compliance audit enforced
  So that multi-tenant isolation and database governance hold end-to-end

  @p0 @regression @mvp-v0.4
  Scenario: Absent tenant claim fails closed with 403
    Given a valid DPoP-bound Bearer token without tenant_id claim
    When calling /api/v1/lend/metrics without verified X-Tenant-Id membership
    Then Fapi2DpopDashboardFilter returns HTTP 403 and clears tenant context in finally

  @p0 @regression @mvp-v0.4
  Scenario: FORCE RLS, composite schema, pooling, TLS, and audit apply
    Given Flyway migrations, security SQL, and lending-runtime config
    When the Golden Principles additions governance and PostgreSQL RLS suites run
    Then NOSUPERUSER NOBYPASSRLS, FORCE RLS, zero USING (true), set_config, verify-full, prepareThreshold=0, pool_mode=transaction, open-in-view=false, and audit hooks exist
