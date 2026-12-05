# TOGAF ADM iteration 1: Phase D (technology NFRs), Phase G (contract compliance), Phase H (backward compatibility), Preliminary guardrail.
# NFRs from business-choreography/lend.md: p95 < 300 ms for synchronous reads; outbox for every state change; OTel attributes.
@mvp @lend @LN-J1
Feature: LEND ADM technology objectives, contract compliance and change rules
  As the lending technology architect
  I want NFRs, contract compliance and backward compatibility tested in CI
  So that the wallet and loan services stay fast, safe and compatible

  Background:
    Given the "LEND" acceptance stack is running
    And shopper "s-1" owns wallet "WL-1"

  @adm-d @p1 @regression @mvp-v0.2 @UC-LN-02
  Scenario: LEND wallet reads meet the 300 ms p95 objective
    # API: GET /api/v1/wallets/{walletId}
    When the "read wallet" operation is called 200 times
    Then the p95 response time is under 300 ms

  @adm-d @p1 @regression @mvp-v0.2 @UC-LN-06
  Scenario: An accepted loan offer survives a broker outage
    # Verify outbox in enhanced-loan-management (NFR: outbox for every state change)
    Given shopper "s-1" has requested loan offers for 20000.00 TRY over 12 months with data-sharing consent
    And the "event broker" is unavailable
    When shopper "s-1" accepts the offer from "bank-a"
    Then the request is accepted
    And an event "evt.ln.loan.disbursed.v1" is emitted after the "event broker" recovers

  @adm-d @p1 @regression @mvp-v0.2 @UC-LN-01
  Scenario: The LEND wallet journey is traceable and leaks no secrets
    When shopper "s-1" tops up wallet "WL-1" with 500.00 TRY by card as top-up "TU-D1"
    Then the trace of the journey carries the attributes "agent.id,consent.id"
    And no secret value appears in logs, events or responses

  @adm-g @p1 @regression @mvp-v0.1
  Scenario Outline: LEND providers conform to their published OpenAPI contracts
    When repository "<repo>" is verified against contract "<contract>"
    Then every documented operation conforms to the contract
    And no undocumented operation is exposed

    @UC-LN-02
    Examples: wallet ledger
      | repo                                             | contract                          |
      | fintechbankx-lendingpayments-loan-lifecycle-core | api/openapi/wallet-ledger-v1.yaml |

    @UC-LN-06
    Examples: loan marketplace
      | repo                     | contract                             |
      | enhanced-loan-management | api/openapi/loan-marketplace-v1.yaml |

    @UC-LN-18
    Examples: credit disclosure
      | repo                                             | contract                                           |
      | fintechbankx-lendingpayments-loan-lifecycle-core | api/openapi/credit-compliance-underwriting-v1.yaml |

  @adm-g @p1 @regression @mvp-v0.2
  Scenario Outline: LEND events conform to their published AsyncAPI contracts
    When the events emitted in the journey are validated against event contract "<contract>" of repository "<repo>"
    Then every emitted event conforms to its schema

    @UC-LN-02
    Examples: wallet ledger
      | repo                                             | contract                           |
      | fintechbankx-lendingpayments-loan-lifecycle-core | api/asyncapi/wallet-ledger-v1.yaml |

    @UC-LN-06
    Examples: loan marketplace
      | repo                     | contract                              |
      | enhanced-loan-management | api/asyncapi/loan-marketplace-v1.yaml |

    @UC-LN-08
    Examples: merchant BNPL
      | repo                     | contract                           |
      | enhanced-loan-management | api/asyncapi/merchant-bnpl-v1.yaml |

  @adm-h @p1 @regression @mvp-v0.2 @UC-LN-02
  Scenario: The wallet ledger contract stays backward compatible
    Given contract "api/openapi/wallet-ledger-v1.yaml" of repository "fintechbankx-lendingpayments-loan-lifecycle-core" at its last release is the compatibility baseline
    When the candidate contract on the main branch is compared with the baseline
    Then no breaking change is reported

  @adm-prelim @p0 @regression @mvp-v0.2 @UC-LN-02
  Scenario: Wallet and loan journeys stay inside the product family
    When shopper "s-1" tops up wallet "WL-1" with 500.00 TRY by card as top-up "TU-P1"
    Then no call leaves the "LEND" product family
