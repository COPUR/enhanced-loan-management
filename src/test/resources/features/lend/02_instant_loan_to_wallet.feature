# Repo: COPUR/enhanced-loan-management (MVP-1 merged PR #9 @a6efd87a; ELMS-31 #3 @91bbf5bc)
#   api/openapi/loan-marketplace-v1.yaml: POST /api/v1/loan-marketplace/offer-requests, GET .../{requestId},
#   POST .../offer-requests/expire, POST .../{requestId}/offers/{offerId}/accept
#   api/asyncapi/loan-marketplace-v1.yaml: evt.ln.offer.received.v1, evt.ln.offer.expired.v1, evt.ln.loan.disbursed.v1,
#   evt.wallet.credited.v1, wallet.credit.failed.v1, evt.ln.loan.disbursement-compensated.v1
# Kaneo: ELMS-36, ELMS-31 (done), ELMS-48 (MVP-2 LN-J2-OFFER)
# Steps v1.1 (STEP-CHANGES-v1.1.md)
@mvp @lend @LN-J2 @UC-LN-05 @UC-LN-06
Feature: Instant cash loan from partner banks credited to the wallet
  As a shopper
  I want to compare offers from partner banks and get the chosen loan in my wallet
  So that I get cash in minutes with a transparent price

  Background:
    Given the "LEND" acceptance stack is running
    And shopper "s-1" owns wallet "WL-1"
    And partner banks "bank-a,bank-b" are onboarded

  @p0 @e2e @smoke @mvp-v0.1
  Scenario: Shopper accepts the best offer and the wallet is credited
    Given shopper "s-1" has requested loan offers for 20000.00 TRY over 12 months with data-sharing consent
    When shopper "s-1" accepts the offer from "bank-a"
    Then offers from "bank-a,bank-b" have been received
    And an event "evt.ln.loan.disbursed.v1" is emitted
    And an event "evt.wallet.credited.v1" is emitted
    And wallet "WL-1" has a balance of 20000.00 TRY

  @p0 @e2e @mvp-v0.3
  Scenario: Wallet credit failure returns the funds to the bank (compensation)
    Given wallet "WL-1" is in state "closed"
    When shopper "s-1" accepts the offer from "bank-a"
    Then an event "wallet.credit.failed.v1" is emitted
    And an event "evt.ln.loan.disbursement-compensated.v1" is emitted

  @p0 @regression @mvp-v0.2
  Scenario: Offers expire after 15 days
    # API: POST /api/v1/loan-marketplace/offer-requests/expire
    Given shopper "s-1" has received loan offers 16 days ago
    When the offer expiry check runs
    Then an event "evt.ln.offer.expired.v1" is emitted
    And the offer from "bank-a" can no longer be accepted

  @p0 @regression @mvp-v0.2
  Scenario: Offers are not requested without data-sharing consent
    When shopper "s-1" requests loan offers for 20000.00 TRY over 12 months without data-sharing consent
    Then the request is forbidden
    And no event "evt.ln.offer.received.v1" is emitted

  @mvp2 @LN-J2-OFFER @p0 @e2e @mvp-v0.2
  Scenario: Consented disclosed best loan offer credits wallet once while expired or unconsented requests are refused
    Given shopper "s-1" has active data-sharing consent and an APR, BSMV, and KKDF disclosure on record
    When shopper "s-1" requests loan offers for 20000.00 TRY over 12 months and accepts the best offer
    Then wallet "WL-1" is credited once for the accepted loan amount
    And an offer older than 15 days is refused when acceptance is attempted
    And a loan offer request without data-sharing consent is refused
