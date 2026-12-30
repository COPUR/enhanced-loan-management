# Card: ELMS-105 | UseCaseId: UC-ELMS-BACKLOG (UC-ELMS-03) | FeatureSetId: ELMS-FS-BACKLOG (ELMS-FS-DEP-01) | FeatureId: ELMS-F-105 (ELMS-F-DEP-02)
@lend @mvp @mvp4 @mvp-v0.4 @UC-ELMS-03 @adm-g @p0 @regression
Feature: Dependency upgrades, Java 25 LTS migration and feature-adoption gate for enhanced-loan-management
  As the owner of the ELMS backlog
  I want COPUR/enhanced-loan-management migrated to Java 25 LTS with aligned dependencies, digest-pinned Dockerfiles and a verified feature-adoption gate
  So that every version bump carries release-notes diff evidence and fail-closed governance without weakening tests or coverage

  Scenario: ELMS-105 upgrades Java 25 LTS, dependencies, digest-pinned Dockerfiles and satisfies the feature-adoption gate
    Given the repository workspace is evaluated for "ELMS-105" dependency modernization
    When the dependency upgrade and feature-adoption gate verification runs
    Then Java 25 LTS toolchains, aligned dependency targets and digest-pinned Dockerfiles pass
    And the release-notes diff report and justified no-adoption record pass with zero open violations

  Scenario: Invalid Java version, unpinned or deprecated Docker image or missing adoption record fails closed
    Given a candidate workspace that violates "ELMS-105" dependency modernization rules
    When the dependency upgrade and feature-adoption gate verification runs on the invalid candidate
    Then the gate rejects the candidate with explicit violation codes and writes zero partial state

  Scenario: Re-running ELMS-105 dependency modernization verification is idempotent
    Given the repository workspace is evaluated for "ELMS-105" dependency modernization
    When the dependency upgrade and feature-adoption gate verification runs twice consecutively
    Then both evaluation reports are identical and no duplicate files or side effects are created
