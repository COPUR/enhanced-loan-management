package com.loanmanagement.runtime.repayment.concurrency;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditReceipt;

import java.util.Objects;

/**
 * Result of a concurrency-guarded loan repayment execution or coalesced idempotent replay.
 */
public record RepaymentConcurrencyReceipt(
        RepaymentAuditReceipt auditReceipt,
        RepaymentConcurrencyOutcome outcome,
        long fencingToken,
        RepaymentConcurrencyOutboxEvent outboxEvent
) {
    public RepaymentConcurrencyReceipt {
        Objects.requireNonNull(auditReceipt, "auditReceipt must not be null");
        Objects.requireNonNull(outcome, "outcome must not be null");
        if (fencingToken < 1L) {
            throw new IllegalArgumentException("fencingToken must be >= 1");
        }
        Objects.requireNonNull(outboxEvent, "outboxEvent must not be null");
    }

    public boolean replayed() {
        return outcome == RepaymentConcurrencyOutcome.REPLAYED_IDEMPOTENT;
    }
}
