package com.loanmanagement.runtime.repayment.audit;

/**
 * Outcome recorded for an auditable loan repayment reconciliation event.
 */
public enum RepaymentAuditOutcomeStatus {
    ACCEPTED,
    REPLAYED,
    REJECTED
}
