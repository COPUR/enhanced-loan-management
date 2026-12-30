package com.loanmanagement.runtime.disbursement.concurrency;

import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditReceipt;

import java.util.Objects;

/**
 * Receipt returned from concurrency-guarded loan disbursement execution, carrying
 * the monotonic fencing token and whether this worker won the primary execution or replayed.
 */
public record DisbursementConcurrencyReceipt(
        DisbursementAuditReceipt auditReceipt,
        DisbursementConcurrencyOutcome outcome,
        long fencingToken,
        int optimisticRetries
) {

    public DisbursementConcurrencyReceipt {
        Objects.requireNonNull(auditReceipt, "auditReceipt must not be null");
        Objects.requireNonNull(outcome, "outcome must not be null");
        if (fencingToken < 1L) {
            throw new IllegalArgumentException("fencingToken must be >= 1");
        }
        if (optimisticRetries < 0) {
            throw new IllegalArgumentException("optimisticRetries must be >= 0");
        }
    }

    public boolean replayed() {
        return outcome == DisbursementConcurrencyOutcome.REPLAYED_IDEMPOTENT;
    }
}
