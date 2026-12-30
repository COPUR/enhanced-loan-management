package com.loanmanagement.runtime.disbursement.concurrency;

/**
 * Outcome of a concurrency-guarded loan disbursement execution.
 */
public enum DisbursementConcurrencyOutcome {
    EXECUTED_PRIMARY,
    REPLAYED_IDEMPOTENT
}
