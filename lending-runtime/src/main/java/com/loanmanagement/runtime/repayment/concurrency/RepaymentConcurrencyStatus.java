package com.loanmanagement.runtime.repayment.concurrency;

/**
 * Explicit outcome status for concurrent loan repayment reconciliation execution.
 */
public enum RepaymentConcurrencyStatus {
    COMMITTED,
    REPLAYED,
    CONFLICT_REJECTED,
    OVERPAYMENT_REJECTED,
    LOCK_TIMEOUT
}
