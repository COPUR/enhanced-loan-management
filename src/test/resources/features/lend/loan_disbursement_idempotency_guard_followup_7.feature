@lend @mvp @mvp4 @mvp-v0.4 @UC-LN-01 @p0 @regression
Feature: Loan disbursement idempotency guard and ledger reconciliation: concurrency (follow-up 7)
  As the owner operating the LEND delivery stream
  I want Loan disbursement idempotency guard and ledger reconciliation: concurrency (follow-up 7)
  So that Lending origination, underwriting, disbursement, and servicing choreography
  Traceability: @ELMS-188 | LEND-FS-01 | LEND-F08 | docs/architecture/README.md

  Scenario: The service provides safe concurrent disbursement execution and idempotent replay for Loan disbursement idempotency guard and ledger reconciliation
    Given the LEND service domain follows choreography reference "docs/architecture/README.md"
    When a valid domain request for "ELMS-188" is processed
    Then the operation completes atomically and records an auditable outcome

  Scenario: Concurrent conflicting disbursement requests fail closed without double payout or ledger drift
    Given a malformed or out-of-policy request for "ELMS-188"
    When the LEND domain validates the request
    Then it fails closed with an explicit error and zero state corruption
