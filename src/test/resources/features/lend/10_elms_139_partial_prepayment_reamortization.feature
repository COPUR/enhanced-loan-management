@lend @mvp @mvp5 @UC-ELMS-22 @ELMS-FS-22 @ELMS-F22 @ELMS-139 @p0 @regression
Feature: Partial loan prepayment and remaining instalment re-amortization
  As a borrower and lending operations team
  I want partial loan prepayments to reduce principal, re-amortize remaining instalments, enforce PostgreSQL RLS tenant isolation, and emit evt.ln.loan.schedule-reamortized.v1 atomically under @Version optimistic locking
  So that loan schedules remain accurate, tenant-isolated, and race-free

  Scenario: Partial prepayment reduces principal, re-amortizes remaining instalments, and emits outbox event atomically
    Given an active tenant-scoped loan with remaining principal 10000.00 TRY, 12 remaining instalments, and version 1
    When a partial prepayment of 2500.00 TRY is applied with expected version 1
    Then the remaining principal is reduced to 7500.00 TRY and version increments to 2
    And the 12 remaining instalments are re-amortized using exact BigDecimal semantics summing to the new total
    And outbox event "evt.ln.loan.schedule-reamortized.v1" is persisted atomically in the same transaction

  Scenario: Stale optimistic lock version or cross-tenant prepayment is rejected
    Given an active tenant-scoped loan at version 2
    When a partial prepayment is submitted with stale version 1 or a different tenant_id
    Then the request is rejected with OptimisticLockException or tenant isolation violation
    And no schedule update or outbox event is persisted
