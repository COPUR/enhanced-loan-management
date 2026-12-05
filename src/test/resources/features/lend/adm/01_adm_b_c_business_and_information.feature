# TOGAF ADM iteration 1: Phase B (business rules) and Phase C (data and application) for the wallet, loan and BNPL MVP.
# Repos: COPUR/fintechbankx-lendingpayments-loan-lifecycle-core (api/openapi/wallet-ledger-v1.yaml, api/asyncapi/wallet-ledger-v1.yaml)
#        COPUR/enhanced-loan-management (api/openapi/loan-marketplace-v1.yaml, api/openapi/merchant-bnpl-v1.yaml and AsyncAPI twins)
@mvp @lend @LN-J2
Feature: LEND ADM layer rules for wallet, loan offers and BNPL
  As the lending product owner
  I want business rules and the data and event contracts behind the MVP tested
  So that the wallet and loan journeys ship without rule or data breaches

  Background:
    Given the "LEND" acceptance stack is running
    And shopper "s-1" owns wallet "WL-1"
    And partner banks "bank-a,bank-b" are onboarded

  @adm-b @p0 @regression @mvp-v0.2 @UC-LN-06
  Scenario: Only one loan offer can be accepted per request
    # API: POST /api/v1/loan-marketplace/offer-requests/{requestId}/offers/{offerId}/accept
    Given shopper "s-1" has requested loan offers for 20000.00 TRY over 12 months with data-sharing consent
    And shopper "s-1" has accepted the offer from "bank-a"
    When shopper "s-1" accepts the offer from "bank-b"
    Then the request is rejected as a conflict
    And wallet "WL-1" has a balance of 20000.00 TRY

  @adm-b @p1 @regression @mvp-v0.2 @UC-LN-08
  Scenario: A BNPL purchase reduces the available limit
    # API: POST /api/v1/bnpl/purchases
    Given shopper "s-1" has a BNPL limit of 6000.00 TRY
    And shopper "s-1" has bought for 1200.00 TRY in 6 instalments on the BNPL limit
    When shopper "s-1" buys for 5000.00 TRY in 6 instalments on the BNPL limit
    Then the request is rejected

  @adm-c @p0 @regression @mvp-v0.2 @UC-LN-02
  Scenario: Wallet events use the CloudEvents envelope
    # Topics: evt.wallet.topped-up.v1 (api/asyncapi/wallet-ledger-v1.yaml)
    When shopper "s-1" tops up wallet "WL-1" with 500.00 TRY by card as top-up "TU-C1"
    Then every emitted event carries the CloudEvents attributes "ce_id,ce_type,traceparent"

  @adm-c @p1 @regression @mvp-v0.2 @UC-LN-02
  Scenario: Card and identity data are masked in LEND logs and events
    When shopper "s-1" tops up wallet "WL-1" with 500.00 TRY by card as top-up "TU-C2"
    Then personal data "card number,national id" is masked in logs and events

  @adm-a @p1 @e2e @mvp-v0.3 @UC-LN-05 @UC-LN-18
  Scenario: The shopper sees the full cost of every offer before choosing
    # Stakeholder concern: borrower protection (APR, BSMV, KKDF). Verify offers link to a disclosure (credit-compliance-underwriting-v1.yaml)
    Given shopper "s-1" has requested loan offers for 20000.00 TRY over 12 months with data-sharing consent
    When shopper "s-1" compares the offers
    Then every offer shows the APR and the total repayment including BSMV and KKDF
