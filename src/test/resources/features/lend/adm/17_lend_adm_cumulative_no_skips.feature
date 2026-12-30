# Card: ELMS-123 | FeatureSetId: ELMS-FS-BDD-01 | FeatureId: ELMS-F-BDD-01
@mvp @lend @adm-g @regression @UC-ELMS-06
Feature: LEND cumulative ADM acceptance suite runs with zero skips
  As the lending product owner
  I want all LEND ADM scenarios executed in the cumulative BDD suite without tag exclusions or skips
  So that business, data, technology, and governance rules are continuously verified in CI

  Background:
    Given the "LEND" acceptance stack is running

  @mvp4 @p0 @mvp-v0.4
  Scenario: Cumulative LEND ADM acceptance suite executes with zero exclusions
    When shopper "s-1" owns wallet "WL-1"
    Then the cumulative LEND ADM suite runs with zero exclusions
