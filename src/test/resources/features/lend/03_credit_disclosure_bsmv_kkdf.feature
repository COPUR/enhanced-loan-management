# Repo: COPUR/fintechbankx-lendingpayments-loan-lifecycle-core (merged ELMS-34 #18 @df77180e)
#   api/openapi/credit-compliance-underwriting-v1.yaml: POST /api/v1/credit-compliance/disclosures, GET .../{disclosureId}
#   api/asyncapi/credit-compliance-underwriting-v1.yaml: evt.ln.pre-contract-disclosed.v1
# Steps v1.1 (STEP-CHANGES-v1.1.md)
@mvp @lend @LN-J2 @UC-LN-18
Feature: Turkish consumer-credit disclosure (APR, BSMV, KKDF)
  As a borrower in Türkiye
  I want the full cost of credit including BSMV and KKDF before I accept
  So that I can compare offers and the lender stays compliant

  Background:
    Given the "LEND" acceptance stack is running

  @p0 @e2e @mvp-v0.1
  Scenario Outline: Pre-contract disclosure shows taxes and APR
    # Expected values must come from the domain expert's worked examples; placeholders until provided
    When a pre-contract disclosure is requested for <principal> TRY at a monthly rate of <rate>% over <months> months
    Then the disclosure shows BSMV, KKDF, total repayment and APR
    And an event "evt.ln.pre-contract-disclosed.v1" is emitted

    Examples:
      | principal | rate | months |
      | 20000.00  | 3.49 | 12     |
      | 5000.00   | 2.99 | 3      |

  @p0 @regression @mvp-v0.2
  Scenario: Loan cannot be accepted without a disclosure on record
    Given no disclosure exists for offer "OF-9"
    When shopper "s-1" accepts offer "OF-9"
    Then the request is rejected as a conflict
