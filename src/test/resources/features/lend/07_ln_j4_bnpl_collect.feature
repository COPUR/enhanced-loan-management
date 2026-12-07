# Repo: COPUR/enhanced-loan-management (MVP-4 LN-J4-BNPL, v0.4)
#   api/openapi/merchant-bnpl-v1.yaml: POST /api/v1/bnpl/limits, GET .../{limitId}, POST /api/v1/bnpl/purchases, POST /api/v1/bnpl/collections/run
#   api/asyncapi/merchant-bnpl-v1.yaml: evt.bnpl.purchase.created.v1, evt.bnpl.instalment.collected.v1, evt.bnpl.instalment.failed.v1 (dunning and card-update retry: NEW in v0.4)
# Builds on (must stay green): @mvp LN-J1 (8/8), @mvp2 LN-J2-OFFER (6/6), @mvp3 LN-J3-COMP (merged 61520a01), regression manifests MVP-2 and MVP-3
# Kaneo: ELMS-32 (BNPL, merged #4), ELMS-29 (LEND-UC epic), epic [MVP4-LEND]
# LOCKED by the Engineering Lead (chmod 444 + orders/mvp4-LEND.eval.sha256). Never edit; any diff = instant revert.
@mvp @mvp4 @LN-J4-BNPL @lend @UC-LN-08
Feature: BNPL instalments are collected once per due date and failures go to dunning
  As a shopper who buys on my BNPL limit
  I want each instalment collected once on its due date, and a failed card handled without losing my limit
  So that I am never charged twice and a declined card does not wipe out my purchase

  Background:
    Given the "LEND" acceptance stack is running
    And shopper "s-1" has a BNPL limit of 6000.00 TRY

  @p0 @e2e @mvp-v0.4
  Scenario: A purchase is collected on the first due date
    Given shopper "s-1" has bought for 1200.00 TRY in 6 instalments on the BNPL limit
    When the BNPL collection for the first due date runs
    Then an event "evt.bnpl.purchase.created.v1" is emitted
    And exactly one event "evt.bnpl.instalment.collected.v1" is emitted for the purchase
    And the available BNPL limit of shopper "s-1" is 5000.00 TRY

  @p0 @regression @mvp-v0.4
  Scenario: Re-running the collection for the same due date does not collect twice
    Given shopper "s-1" has bought for 1200.00 TRY in 6 instalments on the BNPL limit
    And the BNPL collection for the first due date has run
    When the BNPL collection for the first due date runs again
    Then exactly one event "evt.bnpl.instalment.collected.v1" is emitted for the purchase
    And the card of shopper "s-1" is charged once for instalment 1

  @p0 @regression @mvp-v0.4
  Scenario Outline: BNPL rules are enforced
    When shopper "s-1" buys for <amount> TRY in <n> instalments on the BNPL limit
    Then the request is <outcome>

    Examples:
      | amount  | n  | outcome  |
      | 7000.00 | 6  | rejected |
      | 1200.00 | 13 | rejected |

  @p0 @e2e @mvp-v0.4
  Scenario: A declined card puts the instalment into dunning and keeps the limit
    Given shopper "s-1" has bought for 1200.00 TRY in 6 instalments on the BNPL limit
    And the card of shopper "s-1" will be declined
    When the BNPL collection for the first due date runs
    Then an event "evt.bnpl.instalment.failed.v1" is emitted
    And instalment 1 of the purchase is in dunning
    And the available BNPL limit of shopper "s-1" is 4800.00 TRY

  @p1 @regression @mvp-v0.4
  Scenario: A dunning retry with a valid card collects the instalment once
    Given instalment 1 of the purchase of shopper "s-1" is in dunning
    When shopper "s-1" adds a valid card and the dunning retry runs
    Then exactly one event "evt.bnpl.instalment.collected.v1" is emitted for the purchase
    And instalment 1 of the purchase is no longer in dunning
