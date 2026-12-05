# Repo: COPUR/enhanced-loan-management (merged ELMS-32 #4 @f3334936)
#   api/openapi/merchant-bnpl-v1.yaml: POST /api/v1/bnpl/limits, GET .../{limitId}, POST /api/v1/bnpl/purchases, POST /api/v1/bnpl/collections/run
#   api/asyncapi/merchant-bnpl-v1.yaml: evt.bnpl.limit.assigned.v1, evt.bnpl.purchase.created.v1, evt.bnpl.instalment.collected.v1, evt.bnpl.instalment.failed.v1
@mvp @lend @LN-J3 @UC-LN-08
Feature: Merchant BNPL checkout up to 12 instalments
  As a shopper
  I want to buy on my BNPL limit and pay in instalments
  So that I can spread the cost without a new loan application

  Background:
    Given the "LEND" acceptance stack is running in Testcontainers
    And shopper "s-1" has a BNPL limit of "6000.00" TRY

  @p1 @e2e @mvp-v0.2
  Scenario: Purchase on limit is collected on the due date
    When shopper "s-1" buys for "1200.00" TRY in 6 instalments on the BNPL limit
    And the BNPL collection run executes on the first due date
    Then an event "evt.bnpl.purchase.created.v1" is published with CloudEvents headers
    And an event "evt.bnpl.instalment.collected.v1" is published with CloudEvents headers

  @p1 @regression @mvp-v0.2
  Scenario Outline: BNPL rules are enforced
    When shopper "s-1" buys for "<amount>" TRY in <n> instalments on the BNPL limit
    Then the response status is <status>

    Examples:
      | amount  | n  | status |
      | 7000.00 | 6  | 422    |
      | 1200.00 | 13 | 422    |

  @p1 @regression @mvp-v0.3
  Scenario: Failed collection is recorded for dunning
    Given the shopper's card declines
    When the BNPL collection run executes on the first due date
    Then an event "evt.bnpl.instalment.failed.v1" is published with CloudEvents headers
