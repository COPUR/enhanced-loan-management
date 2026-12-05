# Repo: COPUR/enhanced-loan-management (merged ELMS-31 #3 @91bbf5bc)
#   api/openapi/loan-marketplace-v1.yaml: POST /api/v1/loan-marketplace/offer-requests, GET .../{requestId},
#   POST .../offer-requests/expire, POST .../{requestId}/offers/{offerId}/accept
#   api/asyncapi/loan-marketplace-v1.yaml: evt.ln.offer.received.v1, evt.ln.offer.expired.v1, evt.ln.loan.disbursed.v1,
#   evt.wallet.credited.v1, wallet.credit.failed.v1, evt.ln.loan.disbursement-compensated.v1
# Kaneo: ELMS-36, ELMS-31 (done)
@mvp @lend @LN-J2 @UC-LN-05 @UC-LN-06
Feature: Instant cash loan from partner banks credited to the wallet
  As a shopper
  I want to compare offers from partner banks and get the chosen loan in my wallet
  So that I get cash in minutes with a transparent price

  Background:
    Given the "LEND" acceptance stack is running in Testcontainers
    And shopper "s-1" owns active wallet "WL-1"
    And partner banks "bank-a,bank-b" are onboarded

  @p0 @e2e @smoke @mvp-v0.1
  Scenario: Shopper accepts the best offer and the wallet is credited
    When shopper "s-1" requests loan offers for "20000.00" TRY over 12 months with data-sharing consent
    And shopper "s-1" accepts the offer from "bank-a"
    Then offers from "bank-a,bank-b" are received
    And an event "evt.ln.loan.disbursed.v1" is published with CloudEvents headers
    And an event "evt.wallet.credited.v1" is published with CloudEvents headers
    And wallet "WL-1" has a balance of "20000.00" TRY

  @p0 @e2e @mvp-v0.3
  Scenario: Wallet credit failure returns the funds to the bank (compensation)
    Given wallet "WL-1" is in state "closed"
    When shopper "s-1" accepts the offer from "bank-a"
    Then an event "wallet.credit.failed.v1" is published with CloudEvents headers
    And an event "evt.ln.loan.disbursement-compensated.v1" is published with CloudEvents headers

  @p0 @regression @mvp-v0.2
  Scenario: Offers expire after 15 days
    Given shopper "s-1" received offers 16 days ago
    When the offer expiry job runs
    Then an event "evt.ln.offer.expired.v1" is published with CloudEvents headers
    And accepting the offer from "bank-a" is rejected with status 409

  @p0 @regression @mvp-v0.2
  Scenario: Offers are not requested without data-sharing consent
    When shopper "s-1" requests loan offers for "20000.00" TRY over 12 months without data-sharing consent
    Then the response status is 403
    And no event "evt.ln.offer.received.v1" is published
