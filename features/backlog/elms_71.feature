@ELMS-71 @kaneo-backlog
Feature: [DDH] Official Dirham symbol support in wallets, statements and APIs
  As the owner of the ELMS backlog
  I want Kaneo card ELMS-71 delivered as specified
  So that the queued card leaves the backlog with verified behaviour

  @happy
  Scenario: ELMS-71 is implemented as described
    Given the repository COPUR/enhanced-loan-management at main
    When the change for "[DDH] Official Dirham symbol support in wallets, statements and APIs" is applied
    Then the acceptance checks for ELMS-71 pass and a pull request to main is opened

  @negative
  Scenario: Invalid or incomplete input for ELMS-71 fails closed
    Given an input that violates the rules of "[DDH] Official Dirham symbol support in wallets, statements and APIs"
    When the change handles that input
    Then it is rejected with an explicit error and no partial state is written

  @idempotency
  Scenario: Re-running ELMS-71 does not duplicate effects
    Given the change for ELMS-71 was already applied
    When the same operation runs again
    Then the result is unchanged and no duplicate record, file or pull request is created
