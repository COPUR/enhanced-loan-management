package com.loanmanagement.runtime.repayment.recovery;

/**
 * Per-tenant downstream circuit breaker states for repayment reconciliation recovery.
 */
public enum CircuitBreakerState {
    CLOSED,
    OPEN,
    HALF_OPEN
}
