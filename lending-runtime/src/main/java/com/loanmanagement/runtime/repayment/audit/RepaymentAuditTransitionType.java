package com.loanmanagement.runtime.repayment.audit;

/**
 * Auditable transition types in the loan repayment reconciliation audit trail.
 */
public enum RepaymentAuditTransitionType {
    REPAYMENT_APPLIED,
    REPAYMENT_REPLAYED,
    REPAYMENT_PAID_OFF
}
