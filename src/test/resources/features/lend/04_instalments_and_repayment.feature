# Repos: COPUR/enhanced-loan-management (docs/api/openapi.yml: GET /api/v1/loans/{loanId}/installments, POST /api/v1/loans/{loanId}/payments)
#        COPUR/fintechbankx-lendingpayments-loan-lifecycle-core (api/openapi/loan-context.yaml)
# Topics: evt.ln.loan.fully-paid.v1 (ELMS)
@mvp @lend @LN-J4 @UC-LN-09 @UC-LN-12
Feature: Instalment schedule and repayment
  As a borrower
  I want a clear instalment schedule and the option to repay early
  So that I always know what I owe

  Background:
    Given the "LEND" acceptance stack is running in Testcontainers
    And loan "L-1" of "12000.00" TRY over 12 months is disbursed

  @p0 @e2e @smoke @mvp-v0.1
  Scenario: Schedule sums to the total repayment
    When the borrower views the instalments of loan "L-1"
    Then 12 instalments are listed
    And the instalments sum to the disclosed total repayment

  @p1 @e2e @mvp-v0.3
  Scenario: Early payoff closes the loan
    When the borrower pays off loan "L-1" in full
    Then loan "L-1" has status "FULLY_PAID"
    And an event "evt.ln.loan.fully-paid.v1" is published with CloudEvents headers

  @p1 @regression @mvp-v0.3
  Scenario: Overpayment beyond the payoff amount is refused
    When the borrower pays "999999.00" TRY towards loan "L-1"
    Then the response status is 422
