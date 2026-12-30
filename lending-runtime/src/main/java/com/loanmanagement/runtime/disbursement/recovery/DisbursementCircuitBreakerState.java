package com.loanmanagement.runtime.disbursement.recovery;

/**
 * Per-tenant downstream circuit breaker state for loan disbursement recovery.
 */
public enum DisbursementCircuitBreakerState {
    CLOSED,
    OPEN,
    HALF_OPEN
}
