package com.loanmanagement.runtime.repayment.recovery;

/**
 * Outcome recorded for each append-only recovery attempt.
 */
public enum RepaymentRecoveryAttemptOutcome {
    TRANSIENT_FAILURE,
    PERMANENT_FAILURE,
    CIRCUIT_OPEN_REJECTED,
    SUCCEEDED,
    COMPENSATED
}
