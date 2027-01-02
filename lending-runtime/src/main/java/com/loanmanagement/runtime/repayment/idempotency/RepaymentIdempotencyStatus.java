package com.loanmanagement.runtime.repayment.idempotency;

/**
 * Explicit lifecycle states for a loan repayment reconciliation idempotency control record.
 */
public enum RepaymentIdempotencyStatus {
    IN_PROGRESS,
    COMPLETED,
    REJECTED,
    EXPIRED
}
