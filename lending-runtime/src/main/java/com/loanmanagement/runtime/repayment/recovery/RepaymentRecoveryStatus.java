package com.loanmanagement.runtime.repayment.recovery;

/**
 * Explicit lifecycle states for loan repayment schedule reconciliation recovery.
 */
public enum RepaymentRecoveryStatus {
    PENDING_RETRY,
    RECOVERED,
    DEAD_LETTERED,
    COMPENSATED
}
