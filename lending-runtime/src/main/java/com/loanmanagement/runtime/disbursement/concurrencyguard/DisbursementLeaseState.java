package com.loanmanagement.runtime.disbursement.concurrencyguard;

/**
 * Lifecycle states of a per-(tenant, loan) disbursement fencing-token lease.
 */
public enum DisbursementLeaseState {
    ACTIVE,
    RELEASED,
    EXPIRED_SUPERSEDED
}
