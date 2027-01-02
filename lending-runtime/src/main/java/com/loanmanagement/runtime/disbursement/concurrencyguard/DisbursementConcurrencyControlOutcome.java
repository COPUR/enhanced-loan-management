package com.loanmanagement.runtime.disbursement.concurrencyguard;

/**
 * Successful execution outcomes for guarded concurrent loan disbursement requests.
 */
public enum DisbursementConcurrencyControlOutcome {
    EXECUTED_PRIMARY,
    REPLAYED_IDEMPOTENT
}
