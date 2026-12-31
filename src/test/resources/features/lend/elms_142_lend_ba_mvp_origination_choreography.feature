@lend @mvp @mvp4 @mvp-v0.4 @UC-LN-01 @p0 @regression
Feature: LEND BA MVP Iteration: Enhanced loan management MVP domain increments
  As the owner operating the LEND delivery stream
  I want Loan origination, underwriting, disbursement, and servicing choreography delivered as specified
  So that the queued ELMS-142 increment leaves the backlog with verified end-to-end choreography behaviour
  Traceability: @ELMS-142 | UC-ELMS-BACKLOG | ELMS-FS-BACKLOG | ELMS-F-142 | docs/architecture/README.md

  Scenario: ELMS-142 origination, underwriting, disbursement, and servicing choreography completes atomically
    Given the LEND service domain follows choreography reference "docs/architecture/README.md"
    When a valid domain request for "ELMS-142" is processed
    Then the operation completes atomically and records an auditable outcome

  Scenario: Invalid or incomplete input for ELMS-142 fails closed without partial state
    Given a malformed or out-of-policy request for "ELMS-142"
    When the LEND domain validates the request
    Then it fails closed with an explicit error and zero state corruption

  Scenario: Re-running ELMS-142 choreography commands does not duplicate effects
    Given the choreography increment for "ELMS-142" was already applied
    When the same "ELMS-142" operation runs again
    Then the choreography result is unchanged and no duplicate record or outbox event is created
