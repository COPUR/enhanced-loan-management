package com.loanmanagement.runtime.disbursement.concurrency;

/**
 * Explicit fail-closed conflict classifications for concurrent loan disbursements.
 */
public enum ConcurrencyConflictReason {
    IDEMPOTENCY_PAYLOAD_CONFLICT,
    STALE_OPTIMISTIC_VERSION,
    ALREADY_DISBURSED_DIFFERENT_KEY,
    TENANT_CONCURRENCY_QUOTA_EXCEEDED,
    LOCK_ACQUISITION_TIMEOUT,
    CROSS_TENANT_ACCESS_DENIED
}
