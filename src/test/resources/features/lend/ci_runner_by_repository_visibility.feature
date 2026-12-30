# Card: ELMS-168 | FeatureSetId: LEND-FS-01 | FeatureId: LEND-F08
@lend @UC-LN-01 @adm-g
Feature: Select free CI runner by repository visibility in enhanced-loan-management
  As the owner operating the LEND delivery stream
  I want CI workflows to select the runner from repository visibility
  So that public repositories run on free GitHub-hosted ubuntu-latest without exposing self-hosted runners to outside code, and private repositories restore free self-hosted runners

  @p0 @regression @mvp-v0.4
  Scenario: Public repository routes guardrail and required-gate jobs to free ubuntu-latest
    Given the repository "COPUR/enhanced-loan-management" has visibility "public"
    And ".github/workflows/publication-guardrails.yml" and ".github/workflows/required-gates.yml" use visibility-based runs-on expressions
    When GitHub Actions evaluates runner selection for a public repository event
    Then all 8 jobs across both workflows resolve runs-on to "ubuntu-latest"
    And no job targets a self-hosted or paid runner

  @p0 @regression @mvp-v0.4
  Scenario: Private repository restores free self-hosted runners without changing variables or registrations
    Given the repository "COPUR/enhanced-loan-management" has visibility "private"
    When GitHub Actions evaluates runner selection for a private repository event
    Then all 8 jobs across ".github/workflows/publication-guardrails.yml" and ".github/workflows/required-gates.yml" resolve runs-on to self-hosted copur-free labels
    And repository variables and self-hosted runner registrations remain unchanged

  @p0 @regression @mvp-v0.4
  Scenario: Existing quality gates are preserved and no hard-coded self-hosted runner remains
    Given ".github/workflows/publication-guardrails.yml" and ".github/workflows/required-gates.yml" are audited
    When the CI workflow guardrail test suite runs
    Then zero hard-coded self-hosted or copur-free runs-on entries remain in either listed workflow
    And every existing gate, test, journey test, required check name, coverage threshold, and security scan remains intact
