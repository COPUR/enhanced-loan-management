package com.loanmanagement.runtime.disbursement.concurrency;

/**
 * Externalizable Twelve-Factor concurrency guard policy for loan disbursements.
 */
public record DisbursementConcurrencyPolicy(
        int maxConcurrentWorkersPerTenant,
        long lockAcquisitionTimeoutMillis,
        int maxOptimisticRetryAttempts
) {

    public DisbursementConcurrencyPolicy {
        if (maxConcurrentWorkersPerTenant < 1) {
            throw new IllegalArgumentException("maxConcurrentWorkersPerTenant must be >= 1");
        }
        if (lockAcquisitionTimeoutMillis < 1L) {
            throw new IllegalArgumentException("lockAcquisitionTimeoutMillis must be >= 1");
        }
        if (maxOptimisticRetryAttempts < 0) {
            throw new IllegalArgumentException("maxOptimisticRetryAttempts must be >= 0");
        }
    }

    public static DisbursementConcurrencyPolicy defaultPolicy() {
        return new DisbursementConcurrencyPolicy(16, 2000L, 3);
    }
}
