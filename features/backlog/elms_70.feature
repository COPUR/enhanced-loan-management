@ELMS-70 @kaneo-backlog
Feature: [DDH] Multiple wallets per user and holder access restrictions
  As the owner of the ELMS backlog
  I want Kaneo card ELMS-70 delivered as specified
  So that the queued card leaves the backlog with verified behaviour

  @happy
  Scenario: ELMS-70 is implemented as described
    Given the repository COPUR/enhanced-loan-management at main
    When the change for "[DDH] Multiple wallets per user and holder access restrictions" is applied
    Then the acceptance checks for ELMS-70 pass and a pull request to main is opened

  @negative
  Scenario: Invalid or incomplete input for ELMS-70 fails closed
    Given an input that violates the rules of "[DDH] Multiple wallets per user and holder access restrictions"
    When the change handles that input
    Then it is rejected with an explicit error and no partial state is written

  @idempotency
  Scenario: Re-running ELMS-70 does not duplicate effects
    Given the change for ELMS-70 was already applied
    When the same operation runs again
    Then the result is unchanged and no duplicate record, file or pull request is created
