package com.loanmanagement.runtime.repayment.concurrency;

/**
 * Fail-closed rejection reasons enforced by the loan repayment reconciliation concurrency guard.
 */
public enum RepaymentConcurrencyConflictReason {
    IDEMPOTENCY_PAYLOAD_CONFLICT,
    STALE_OPTIMISTIC_VERSION,
    OVERPAYMENT_EXCEEDS_PAYOFF,
    PRE_REPAYMENT_BALANCE_DRIFT,
    LOAN_ALREADY_PAID_OFF,
    TENANT_CONCURRENCY_QUOTA_EXCEEDED,
    LOCK_ACQUISITION_TIMEOUT,
    CROSS_TENANT_ACCESS_DENIED,
    CURRENCY_MISMATCH,
    DISALLOWED_ACTOR_ROLE
}
