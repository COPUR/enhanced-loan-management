package com.loanmanagement.runtime.disbursement.concurrencyguard;

/**
 * Explicit fail-closed violation reasons raised by the loan disbursement concurrency control guard.
 */
public enum DisbursementConcurrencyViolationReason {
    IDEMPOTENCY_PAYLOAD_CONFLICT,
    ALREADY_DISBURSED_DIFFERENT_KEY,
    STALE_OPTIMISTIC_VERSION,
    STALE_FENCING_TOKEN,
    LEASE_ACQUISITION_TIMEOUT,
    TENANT_CONCURRENCY_QUOTA_EXCEEDED,
    CROSS_TENANT_ACCESS_DENIED,
    PRINCIPAL_AMOUNT_MISMATCH,
    CURRENCY_MISMATCH
}
