@UC-ELMS-05 @ELMS-FS-GP-01 @ELMS-F-GP-09 @ELMS-117 @mvp-1
Feature: Enhanced Loan Management Golden Principles v4.0 Conformance Audit (ELMS-117)
  As an Architecture Governance and Platform Engineering team
  I want a read-only Golden Principles v4.0, banking-rules, and Java 25 LTS scope audit of COPUR/enhanced-loan-management at main (d8f511d)
  So that every BLOCKER, CRITICAL, and STANDARD finding is mapped to actionable fix areas separated from Dispatch 12 without modifying production or test code

  # WorkflowIdPattern: /lend/enhanced-loan-gp/golden-principles-conformance/mvp-1/enh-loan-gp-audit/v01/audit-scorecard

  Background:
    Given the target repository is "COPUR/enhanced-loan-management" at baseline main commit "d8f511d"
    And production and test code are left unmodified

  Scenario: Read-only audit evaluates Java 21 declarations, Dockerfile digests, JPA/BIAN rules, and OIDC config
    When the auditor inspects build.gradle, CI workflows, Dockerfiles, application configs, and src/main/java
    Then every finding is emitted in "[SEVERITY][RULE-ID] file:line" format
    And Java 21 build/CI/Docker declarations are flagged as [BLOCKER][GP-01] for Dispatch 12
    And unsafe ddl-auto and missing @Version/outbox are flagged as [BLOCKER][RULE-DB-09] and [BLOCKER][RULE-DB-12]
    And any open BLOCKER keeps the conformance gate red
