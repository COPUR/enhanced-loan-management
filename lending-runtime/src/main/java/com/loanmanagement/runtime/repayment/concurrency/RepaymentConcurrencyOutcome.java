package com.loanmanagement.runtime.repayment.concurrency;

/**
 * Successful concurrency-guarded repayment execution outcomes.
 */
public enum RepaymentConcurrencyOutcome {
    EXECUTED_PRIMARY,
    REPLAYED_IDEMPOTENT
}
