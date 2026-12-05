# Repo: COPUR/fintechbankx-lendingpayments-loan-lifecycle-core (merged ELMS-30 #17 @9f8a6cc0)
#   api/openapi/wallet-ledger-v1.yaml: POST /api/v1/wallets, GET /api/v1/wallets/{walletId},
#   POST /api/v1/wallets/{walletId}/top-ups, /checkout-payments, /refunds
#   api/asyncapi/wallet-ledger-v1.yaml: evt.acc.account.v1, evt.wallet.topped-up.v1, evt.wallet.debited.v1, evt.wallet.refunded.v1
# Kaneo: ELMS-36 (LN-J epic), ELMS-30 (done)
# Steps v1.1 (STEP-CHANGES-v1.1.md): "as top-up <ref>" = the Idempotency-Key header; @e2e Given steps drive the real API
@mvp @lend @LN-J1 @UC-LN-01 @UC-LN-02 @UC-LN-03 @UC-LN-04
Feature: E-money wallet everyday use
  As a shopper
  I want to open a wallet, top it up, pay at checkout and get instant refunds
  So that I can shop with one balance

  Background:
    Given the "LEND" acceptance stack is running
    And shopper "s-1" has passed KYC

  @p0 @e2e @smoke @mvp-v0.1
  Scenario: Open, top up, pay and refund
    Given shopper "s-1" has opened wallet "WL-1"
    And shopper "s-1" has topped up wallet "WL-1" with 500.00 TRY by card as top-up "TU-1"
    And shopper "s-1" has paid 120.00 TRY at checkout from wallet "WL-1" for order "O-1"
    When the merchant refunds order "O-1" to wallet "WL-1"
    Then wallet "WL-1" has a balance of 500.00 TRY
    And events "evt.wallet.topped-up.v1,evt.wallet.debited.v1,evt.wallet.refunded.v1" are emitted in that order

  @p0 @regression @mvp-v0.2
  Scenario: Checkout above the balance is refused
    Given wallet "WL-1" has a balance of 50.00 TRY
    When shopper "s-1" pays 120.00 TRY at checkout from wallet "WL-1" for order "O-2"
    Then the request is rejected
    And the refusal reason is "insufficient-funds"
    And no event "evt.wallet.debited.v1" is emitted

  @p0 @regression @mvp-v0.2
  Scenario: Wallet opening is refused without KYC
    Given shopper "s-2" has failed KYC
    When shopper "s-2" opens wallet "WL-2"
    Then the request is forbidden

  @p0 @regression @mvp-v0.1
  Scenario: Replayed top-up does not credit twice
    Given shopper "s-1" has topped up wallet "WL-1" with 500.00 TRY by card as top-up "TU-2"
    When the same request is retried
    Then the retry returns the original outcome without a second side effect
    And exactly one event "evt.wallet.topped-up.v1" is emitted for "TU-2"

  @p1 @regression @mvp-v0.3
  Scenario: Refund larger than the original order is refused
    Given shopper "s-1" has paid 120.00 TRY at checkout from wallet "WL-1" for order "O-3"
    When the merchant refunds 200.00 TRY of order "O-3" to wallet "WL-1"
    Then the request is rejected
