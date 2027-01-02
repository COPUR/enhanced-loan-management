package com.loanmanagement.runtime.repayment.idempotency;

/**
 * Explicit event types recorded in the append-only SHA-256 hash-chained repayment idempotency journal.
 */
public enum RepaymentIdempotencyEventType {
    CLAIM_ACQUIRED,
    REPAYMENT_COMMITTED,
    IDEMPOTENT_REPLAY,
    CONFLICT_REJECTED,
    IN_PROGRESS_REJECTED,
    LEASE_RECLAIMED,
    RECORD_EXPIRED
}
