package com.loanmanagement.runtime.repayment.concurrency;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditReceipt;

import java.util.Objects;
import java.util.UUID;

/**
 * Result of executing a loan repayment reconciliation request under concurrency control.
 */
public record RepaymentConcurrencyOutcome(
        UUID concurrencyId,
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        RepaymentConcurrencyStatus status,
        boolean replayed,
        int versionRetriesUsed,
        RepaymentAuditReceipt repaymentReceipt,
        RepaymentConcurrencyEvent event,
        RepaymentConcurrencyOutboxEvent outboxEvent
) {

    public RepaymentConcurrencyOutcome {
        Objects.requireNonNull(concurrencyId, "concurrencyId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(status, "status must not be null");
        if (versionRetriesUsed < 0) {
            throw new IllegalArgumentException("versionRetriesUsed must be >= 0");
        }
        Objects.requireNonNull(repaymentReceipt, "repaymentReceipt must not be null");
        Objects.requireNonNull(event, "event must not be null");
        Objects.requireNonNull(outboxEvent, "outboxEvent must not be null");
    }
}
