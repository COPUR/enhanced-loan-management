@lend @mvp @mvp4 @mvp-v0.4 @UC-LN-01 @p0 @regression
Feature: Loan repayment schedule reconciliation and principal-interest balance check: idempotency (follow-up 14)
  As the owner operating the LEND delivery stream
  I want Loan repayment schedule reconciliation and principal-interest balance check: idempotency (follow-up 14)
  So that Lending origination, underwriting, disbursement, and servicing choreography
  Traceability: @ELMS-198 | LEND-FS-01 | LEND-F08 | docs/architecture/README.md

  Scenario: The service provides idempotent handling of repeated requests for Loan repayment schedule reconciliation and principal-interest balance check
    Given the LEND service domain follows choreography reference "docs/architecture/README.md"
    When a valid domain request for "ELMS-198" is processed
    Then the operation completes atomically and records an auditable outcome

  Scenario: Overpayment or negative balance drift triggers fail-closed reconciliation rejection without mutating ledger
    Given a malformed or out-of-policy request for "ELMS-198"
    When the LEND domain validates the request
    Then it fails closed with an explicit error and zero state corruption
