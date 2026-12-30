package com.loanmanagement.runtime.disbursement.recovery;

/**
 * Explicit lifecycle states for loan disbursement recovery records.
 */
public enum DisbursementRecoveryStatus {
    PENDING_RETRY,
    RECOVERED,
    DEAD_LETTERED,
    COMPENSATED
}
