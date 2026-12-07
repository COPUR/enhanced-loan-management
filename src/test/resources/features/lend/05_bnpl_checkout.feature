# Repo: COPUR/enhanced-loan-management (merged ELMS-32 #4 @f3334936; extended in MVP-4 LN-J4-BNPL 07_ln_j4_bnpl_collect.feature)
#   api/openapi/merchant-bnpl-v1.yaml: POST /api/v1/bnpl/limits, GET .../{limitId}, POST /api/v1/bnpl/purchases, GET .../{purchaseId}, PATCH .../{purchaseId}/funding-source, POST .../{purchaseId}/dunning/retry, POST /api/v1/bnpl/collections/run
#   api/asyncapi/merchant-bnpl-v1.yaml: evt.bnpl.limit.assigned.v1, evt.bnpl.purchase.created.v1, evt.bnpl.instalment.collected.v1, evt.bnpl.instalment.failed.v1
# Steps v1.1 (STEP-CHANGES-v1.1.md) — MVP-4 dunning & card-update retry covered by ELMS-55 / 07_ln_j4_bnpl_collect.feature
@mvp @lend @LN-J3 @UC-LN-08
Feature: Merchant BNPL checkout up to 12 instalments
  As a shopper
  I want to buy on my BNPL limit and pay in instalments
  So that I can spread the cost without a new loan application

  Background:
    Given the "LEND" acceptance stack is running
    And shopper "s-1" has a BNPL limit of 6000.00 TRY

  @p1 @e2e @mvp-v0.2
  Scenario: Purchase on limit is collected on the due date
    # API: POST /api/v1/bnpl/collections/run
    Given shopper "s-1" has bought for 1200.00 TRY in 6 instalments on the BNPL limit
    When the BNPL collection for the first due date runs
    Then an event "evt.bnpl.purchase.created.v1" is emitted
    And an event "evt.bnpl.instalment.collected.v1" is emitted

  @p1 @regression @mvp-v0.2
  Scenario Outline: BNPL rules are enforced
    When shopper "s-1" buys for <amount> TRY in <n> instalments on the BNPL limit
    Then the request is <outcome>

    Examples:
      | amount  | n  | outcome  |
      | 7000.00 | 6  | rejected |
      | 1200.00 | 13 | rejected |

  @p1 @regression @mvp-v0.3
  Scenario: Failed collection is recorded for dunning
    Given the card of shopper "s-1" will be declined
    When the BNPL collection for the first due date runs
    Then an event "evt.bnpl.instalment.failed.v1" is emitted
