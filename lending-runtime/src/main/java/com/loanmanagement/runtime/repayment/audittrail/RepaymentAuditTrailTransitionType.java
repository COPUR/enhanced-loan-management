package com.loanmanagement.runtime.repayment.audittrail;

/**
 * Auditable state transition types recorded in the ELMS-200 repayment reconciliation audit trail.
 */
public enum RepaymentAuditTrailTransitionType {
    REPAYMENT_ALLOCATED,
    REPAYMENT_PAYOFF_SETTLED,
    REPAYMENT_REPLAY_ATTESTED,
    CHECKPOINT_SEALED
}
