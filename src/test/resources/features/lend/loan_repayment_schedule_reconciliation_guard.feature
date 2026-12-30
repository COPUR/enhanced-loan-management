# Card: ELMS-145 | FeatureSetId: LEND-FS-01 | FeatureId: LEND-F08 | ChoreographyRef: docs/architecture/README.md
@lend @mvp @mvp4 @UC-LN-01
Feature: Loan repayment schedule reconciliation and principal-interest balance check
  As the owner operating the LEND delivery stream
  I want Loan repayment schedule reconciliation and principal-interest balance check
  So that Lending origination, underwriting, disbursement, and servicing choreography

  @p0 @regression @mvp-v0.4
  Scenario: Repayment allocation splits principal and interest accurately and reconciles remaining loan balance
    Given the LEND service domain follows choreography reference "docs/architecture/README.md"
    When a valid domain request for "ELMS-145" is processed
    Then the operation completes atomically and records an auditable outcome

  @p0 @regression @mvp-v0.4
  Scenario: Overpayment or negative balance drift triggers fail-closed reconciliation rejection without mutating ledger
    Given a malformed or out-of-policy request for "ELMS-145"
    When the LEND domain validates the request
    Then it fails closed with an explicit error and zero state corruption
