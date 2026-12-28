@UC-ELMS-05 @ELMS-FS-GP-01 @ELMS-F-GP-12 @ELMS-141
Feature: Salary transfer interest rate discount recalculation under PostgreSQL RLS

  Background:
    Given a multi-tenant PostgreSQL database with RLS enforced via "app.current_tenant"
    And tenant "tenant-a" has an active loan "LN-141-001" with annual interest rate 7.5000% and version 0
    And the tenant salary transfer policy requires at least 3 consecutive monthly deposits and minimum salary 15000.00 AED
    And the eligible rate margin reduction is 0.7500% with a minimum floor rate of 3.5000%

  @happy-path @outbox @optimistic-locking
  Scenario: Apply salary transfer rate discount and emit outbox event atomically
    When tenant "tenant-a" verifies salary transfer for loan "LN-141-001" with 3 consecutive deposits of 18500.00 AED at expected version 0
    Then the loan annual interest rate is reduced to 6.7500% with exact BigDecimal precision
    And the loan ledger version increments to 1
    And a transactional outbox event "evt.ln.loan.rate-discount-applied.v1" is persisted atomically in the same tenant scope

  @validation @frequency
  Scenario: Reject rate discount when salary deposit frequency is below policy minimum
    When tenant "tenant-a" attempts salary transfer discount for loan "LN-141-001" with 2 consecutive deposits of 18500.00 AED
    Then the rate discount request is rejected due to insufficient salary deposit frequency
    And the loan annual interest rate remains 7.5000%
    And no "evt.ln.loan.rate-discount-applied.v1" outbox event is written

  @validation @threshold
  Scenario: Reject rate discount when verified salary is below minimum threshold
    When tenant "tenant-a" attempts salary transfer discount for loan "LN-141-001" with 4 consecutive deposits of 12000.00 AED
    Then the rate discount request is rejected due to salary below minimum threshold
    And the loan annual interest rate remains 7.5000%
    And no "evt.ln.loan.rate-discount-applied.v1" outbox event is written

  @optimistic-locking @concurrency
  Scenario: Reject stale version update on concurrent salary transfer discount
    When tenant "tenant-a" submits a salary transfer discount for loan "LN-141-001" with stale expected version 99
    Then the request fails with OptimisticLockException
    And no "evt.ln.loan.rate-discount-applied.v1" outbox event is written

  @rls @tenant-isolation
  Scenario: Block cross-tenant salary transfer rate discount access under RLS
    When tenant "tenant-b" attempts to apply a salary transfer discount to loan "LN-141-001" owned by "tenant-a"
    Then access is denied under tenant isolation
    And no "evt.ln.loan.rate-discount-applied.v1" outbox event is written
