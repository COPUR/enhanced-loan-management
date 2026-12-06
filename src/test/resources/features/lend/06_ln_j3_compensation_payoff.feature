# Repo: COPUR/enhanced-loan-management (MVP-3 LN-J3-COMP, v0.3)
#   api/openapi/loan-marketplace-v1.yaml: POST /api/v1/loan-marketplace/offer-requests/{requestId}/offers/{offerId}/accept (credit step fails -> compensate)
#   loan servicing: pay-off and part-payment endpoints on a disbursed loan (NEW in v0.3 unless already present; BDAT decides the path)
#   Events: wallet.credit.failed.v1, evt.ln.loan.disbursement-compensated.v1, evt.ln.loan.fully-paid.v1, evt.ln.loan.disbursed.v1
# Builds on (must stay green): @mvp LN-J1 (8/8) and @mvp2 LN-J2-OFFER (6/6)
# Kaneo: ELMS-29 (LEND-UC epic), ELMS-43 (journey regression), epic [MVP3-LEND]
# LOCKED by the Engineering Lead (chmod 444 + orders/mvp3-LEND.eval.sha256). Never edit; any diff = instant revert.
@mvp @mvp3 @LN-J3-COMP @lend @UC-LN-05 @UC-LN-06 @UC-LN-08
Feature: Loan disbursement compensation, early payoff and overpayment guard
  As a shopper who borrows into my wallet
  I want funds returned to the bank when my wallet cannot be credited and to settle a loan early without overpaying
  So that I am never charged for money I did not receive and never pay more than I owe

  Background:
    Given the "LEND" acceptance stack is running
    And shopper "s-1" has requested loan offers for 20000.00 TRY over 12 months with data-sharing consent

  @p0 @e2e @mvp-v0.3
  Scenario: Wallet credit failure returns the funds to the bank exactly once
    Given wallet "WL-1" is in state "closed"
    When shopper "s-1" accepts the offer from "bank-a"
    Then an event "wallet.credit.failed.v1" is emitted
    And exactly one event "evt.ln.loan.disbursement-compensated.v1" is emitted for the accepted offer
    And no loan is active for shopper "s-1"
    And wallet "WL-1" has a balance of 0.00 TRY

  @p0 @regression @mvp-v0.3
  Scenario: Retrying the acceptance after a compensated disbursement does not disburse again
    Given wallet "WL-1" is in state "closed"
    And shopper "s-1" has accepted the offer from "bank-a" and it was compensated
    When the same acceptance request is retried
    Then the retry returns the original outcome without a second side effect
    And no event "evt.ln.loan.disbursed.v1" is emitted

  @p0 @e2e @mvp-v0.3
  Scenario: Early payoff closes the loan
    Given loan "L-1" of 12000.00 TRY over 12 months has been disbursed
    When the borrower pays off loan "L-1" in full
    Then loan "L-1" has status "FULLY_PAID"
    And an event "evt.ln.loan.fully-paid.v1" is emitted

  @p0 @regression @mvp-v0.3
  Scenario: Overpayment beyond the payoff amount is refused
    Given loan "L-1" of 12000.00 TRY over 12 months has been disbursed
    When the borrower pays 999999.00 TRY towards loan "L-1"
    Then the request is rejected
    And loan "L-1" keeps its outstanding balance
