# Card: ELMS-130 | FeatureSetId: ELMS-FS-GP-01 | FeatureId: ELMS-F-GP-12
@lend @adm-g @mvp @UC-ELMS-05
Feature: Enhanced Loan Management Golden Principles v4.0 BLOCKER and CRITICAL fixes
  As the lending architect
  I want all Golden Principles v4.0 BLOCKER and CRITICAL findings from ELMS-117 remediated
  So that Hibernate ddl-auto is validate, JPA open-in-view is false, cleartext OIDC fallbacks are removed, and aggregates/outbox enforce optimistic locking and FOR UPDATE SKIP LOCKED

  @p0 @regression @mvp-v0.4
  Scenario: Hibernate ddl-auto, JPA open-in-view, and fail-closed OIDC configuration are enforced
    Given application-enterprise-minimal.yml, application-docker.yml, and application-simple.yml
    When the Golden Principles v4.0 compliance suite runs
    Then ddl-auto is validate with zero update or create-drop settings
    And spring.jpa.open-in-view is false
    And application-enterprise-minimal.yml contains no cleartext http://localhost:8091 OIDC fallback

  @p0 @regression @mvp-v0.4
  Scenario: Aggregates enforce @Version optimistic locking and outbox relay uses FOR UPDATE SKIP LOCKED
    Given the lending-runtime JPA persistence and outbox relay layer
    When concurrent state updates and outbox polling execute
    Then aggregates enforce @Version optimistic locking and outbox polling uses FOR UPDATE SKIP LOCKED
