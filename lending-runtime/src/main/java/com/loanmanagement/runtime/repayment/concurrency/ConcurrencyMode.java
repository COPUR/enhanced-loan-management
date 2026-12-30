package com.loanmanagement.runtime.repayment.concurrency;

/**
 * Concurrency control strategy for loan repayment schedule reconciliation.
 */
public enum ConcurrencyMode {
    OPTIMISTIC_FAIL_FAST,
    SERIALIZED_RETRY
}
