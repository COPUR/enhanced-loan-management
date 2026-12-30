# Card: ELMS-119 | FeatureSetId: ELMS-FS-DEP-01 | FeatureId: ELMS-F-DEP-06
# WorkflowIdPattern: /lend/enhanced-loan-dep/dependency-modernization/mvp-1/enh-loan-upgrades/v01/upgrade-java25-boot4
@lend @adm-g @UC-ELMS-02
Feature: Enhanced Loan Management Java 25 LTS & Spring Boot 4.2.1 Modernization (ELMS-119)
  As a Platform Engineering and Security team
  I want to migrate COPUR/enhanced-loan-management from Java 21 / Spring Boot 3.4.3 / Gradle 8.14.2 to Java 25 LTS / Spring Boot 4.2.1 / Gradle 9.9.4 with digest-pinned Java 25 Dockerfiles
  So that EOL Java 21 / Boot 3.4 / milestone spring-ai dependencies are replaced with supported GA releases passing RULE-GATE-04

  Background:
    Given the locked test Elms119DepUpgradesLockedTest is committed read-only (chmod 444) before any build or Dockerfile changes

  @p0 @regression @mvp-v0.4
  Scenario: Build, wrapper, and all 5 Dockerfiles target Java 25 LTS, Spring Boot 4.2.1, and Gradle 9.9.4
    When build.gradle, gradle-wrapper.properties, and all 5 Dockerfiles are verified
    Then Java 25 LTS, Spring Boot 4.2.1, Gradle 9.9.4, and digest-pinned Java 25 JRE runtime images are declared
    And milestone spring-ai 1.0.0-M5 is replaced with GA

  @p0 @regression @mvp-v0.4
  Scenario: Every version upgrade passes the RULE-GATE-04 feature-adoption gate
    When docs/audit/ELMS-119-FEATURE-ADOPTION.md is inspected
    Then every upgraded library records its release-notes diff and adoption or no-adoption decision
