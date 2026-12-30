package com.loanmanagement.runtime.disbursement.recovery;

/**
 * Outcome recorded for each append-only loan disbursement recovery attempt.
 */
public enum DisbursementRecoveryAttemptOutcome {
    TRANSIENT_FAILURE,
    PERMANENT_FAILURE,
    CIRCUIT_OPEN_REJECTED,
    SUCCEEDED,
    COMPENSATED
}
