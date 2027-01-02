package com.loanmanagement.runtime.disbursement.concurrencyguard;

import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditReceipt;

import java.util.Objects;

/**
 * Receipt returned for a concurrency-guarded loan disbursement execution or idempotent replay.
 */
public record DisbursementConcurrencyControlReceipt(
        DisbursementAuditReceipt auditReceipt,
        DisbursementConcurrencyControlOutcome outcome,
        long fencingToken,
        boolean leaseTakenOver,
        DisbursementConcurrencyOutboxEvent concurrencyOutboxEvent
) {
    public DisbursementConcurrencyControlReceipt {
        Objects.requireNonNull(auditReceipt, "auditReceipt must not be null");
        Objects.requireNonNull(outcome, "outcome must not be null");
        if (fencingToken < 1L) {
            throw new IllegalArgumentException("fencingToken must be >= 1");
        }
        Objects.requireNonNull(concurrencyOutboxEvent, "concurrencyOutboxEvent must not be null");
    }

    public boolean replayed() {
        return outcome == DisbursementConcurrencyControlOutcome.REPLAYED_IDEMPOTENT;
    }
}
