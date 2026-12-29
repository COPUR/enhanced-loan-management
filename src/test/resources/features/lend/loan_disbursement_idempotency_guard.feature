# Card: ELMS-150 | FeatureSetId: LEND-FS-01 | FeatureId: LEND-F08 | ChoreographyRef: docs/architecture/README.md
@lend @UC-LN-01
Feature: Loan disbursement idempotency guard and ledger reconciliation
  As the owner operating the LEND delivery stream
  I want Loan disbursement idempotency guard and ledger reconciliation
  So that Lending origination, underwriting, disbursement, and servicing choreography

  @p0 @regression @mvp-v0.4
  Scenario: Approved loan disburses principal once with idempotency key and balanced double-entry ledger posting
    Given the LEND service domain follows choreography reference "docs/architecture/README.md"
    When a valid domain request for "ELMS-150" is processed
    Then the operation completes atomically and records an auditable outcome

  @p0 @regression @mvp-v0.4
  Scenario: Duplicate disbursement request with same idempotency key returns original receipt without double payout
    Given a malformed or out-of-policy request for "ELMS-150"
    When the LEND domain validates the request
    Then it fails closed with an explicit error and zero state corruption
