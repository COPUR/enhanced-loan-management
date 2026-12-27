@lend @mvp @mvp5 @UC-ELMS-22 @ELMS-FS-22 @ELMS-F22 @p0 @regression
Feature: Enhanced loan management golden principles additions
  Scenario: Absent tenant claim fails closed with 403
    Given a valid DPoP-bound Bearer token without tenant_id claim
    When calling /api/v1/lend/metrics without verified X-Tenant-Id membership
    Then Fapi2DpopDashboardFilter returns HTTP 403 and clears tenant context in finally

  Scenario: FORCE RLS, composite schema, pooling, TLS, and audit apply
    Given Flyway migrations, security SQL, and lending-runtime config
    Then NOSUPERUSER NOBYPASSRLS, FORCE RLS, zero USING (true), set_config, verify-full, prepareThreshold=0, pool_mode=transaction, open-in-view=false, and audit hooks exist
