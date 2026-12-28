@lend @mvp @mvp5 @UC-ELMS-05 @ELMS-FS-GP-01 @ELMS-F-GP-12 @ELMS-140 @p0 @regression
Feature: Early loan repayment fee calculation and hardship fee waiver governance
  As a lending operations officer
  I want early repayment fees calculated accurately and hardship fee waivers authorized against tenant policy limits under PostgreSQL RLS with atomic outbox emission
  So that unauthorized fee cancellations are blocked and fee ledger state stays consistent

  Scenario: Authorized hardship waiver within tenant policy limit waives fee and emits evt.ln.loan.fee-waived.v1 atomically
    Given an active tenant-scoped loan with early repayment fee 450.00 TRY and tenant waiver limit 1000.00 TRY
    When an authorized officer submits a hardship fee waiver for 450.00 TRY with expected version 1
    Then the fee ledger balance is reduced to 0.00 TRY and version increments to 2
    And outbox event "evt.ln.loan.fee-waived.v1" is persisted atomically in the same transaction

  Scenario: Waiver exceeding tenant policy limit, unauthorized role, stale version, or cross-tenant request is rejected
    Given a tenant waiver limit of 1000.00 TRY
    When a waiver exceeds the limit, lacks hardship authorization, uses a stale version, or targets another tenant
    Then the request is rejected and no ledger update or outbox event is persisted
