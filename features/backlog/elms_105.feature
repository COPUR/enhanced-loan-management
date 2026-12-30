# Card: ELMS-105 | UseCaseId: UC-ELMS-BACKLOG | FeatureSetId: ELMS-FS-BACKLOG | FeatureId: ELMS-F-105
@ELMS-105 @kaneo-backlog
Feature: Dependency Upgrades, Java 25 LTS & Feature-Adoption Gate for enhanced-loan-management
  As the owner of the ELMS backlog
  I want Kaneo card ELMS-105 delivered as specified
  So that the queued card leaves the backlog with verified behaviour

  @happy
  Scenario: ELMS-105 is implemented as described
    Given the repository COPUR/enhanced-loan-management at main
    When the change for "Dependency Upgrades, Java 25 LTS & Feature-Adoption Gate for enhanced-loan-management" is applied
    Then the acceptance checks for ELMS-105 pass and a pull request to main is opened

  @negative
  Scenario: Invalid or incomplete input for ELMS-105 fails closed
    Given an input that violates the rules of "Dependency Upgrades, Java 25 LTS & Feature-Adoption Gate for enhanced-loan-management"
    When the change handles that input
    Then it is rejected with an explicit error and no partial state is written

  @idempotency
  Scenario: Re-running ELMS-105 does not duplicate effects
    Given the change for ELMS-105 was already applied
    When the same operation runs again
    Then the result is unchanged and no duplicate record, file or pull request is created
