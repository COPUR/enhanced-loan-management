package com.loanmanagement.runtime.repayment.concurrency;

/**
 * Append-only concurrency audit event types for loan repayment reconciliation.
 */
public enum RepaymentConcurrencyEventType {
    COMMITTED,
    REPLAYED,
    VERSION_CONFLICT,
    IDEMPOTENCY_CONFLICT,
    OVERPAYMENT_REJECTED,
    LOCK_TIMEOUT
}
