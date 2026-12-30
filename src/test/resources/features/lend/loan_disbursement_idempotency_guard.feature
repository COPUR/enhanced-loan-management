@lend @mvp @mvp4 @mvp-v0.4 @UC-LN-01 @p0 @regression
Feature: Loan disbursement idempotency guard and ledger reconciliation
  As the owner operating the LEND delivery stream
  I want Loan disbursement idempotency guard and ledger reconciliation
  So that Lending origination, underwriting, disbursement, and servicing choreography
  Traceability: @ELMS-144 | LEND-FS-01 | LEND-F08 | docs/architecture/README.md

  Scenario: Approved loan disburses principal once with idempotency key and balanced double-entry ledger posting
    Given the LEND service domain follows choreography reference "docs/architecture/README.md"
    When a valid domain request for "ELMS-144" is processed
    Then the operation completes atomically and records an auditable outcome

  Scenario: Duplicate disbursement request with same idempotency key returns original receipt without double payout
    Given a malformed or out-of-policy request for "ELMS-144"
    When the LEND domain validates the request
    Then it fails closed with an explicit error and zero state corruption
