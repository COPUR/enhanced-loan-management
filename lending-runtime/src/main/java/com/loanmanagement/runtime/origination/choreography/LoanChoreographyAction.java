package com.loanmanagement.runtime.origination.choreography;

/**
 * BIAN action terms applied to the Loan Origination Choreography Control Record.
 */
public enum LoanChoreographyAction {
    INITIATE,
    EVALUATE_UNDERWRITING,
    EXECUTE_DISBURSEMENT,
    ACTIVATE_SERVICING,
    COMPENSATE
}
