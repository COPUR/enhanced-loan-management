package com.loanmanagement.runtime.origination.choreography;

/**
 * Explicit BIAN Control Record lifecycle states for LEND origination-to-servicing choreography.
 */
public enum LoanChoreographyStatus {
    INITIATED,
    UNDERWRITING_APPROVED,
    UNDERWRITING_DECLINED,
    DISBURSED,
    SERVICING_ACTIVE,
    COMPENSATED
}
