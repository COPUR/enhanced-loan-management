package com.loanmanagement.runtime.repayment.idempotency;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditReceipt;

import java.util.Objects;
import java.util.UUID;

/**
 * Result of executing or idempotently replaying a reconciled loan repayment request.
 */
public record RepaymentIdempotencyOutcome(
        UUID recordId,
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        RepaymentIdempotencyStatus status,
        boolean replayed,
        int replayCount,
        String payloadFingerprint,
        RepaymentAuditReceipt repaymentReceipt,
        RepaymentIdempotencyEvent latestEvent,
        RepaymentIdempotencyOutboxEvent outboxEvent
) {
    public RepaymentIdempotencyOutcome {
        Objects.requireNonNull(recordId, "recordId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(status, "status must not be null");
        if (replayCount < 0) {
            throw new IllegalArgumentException("replayCount must be >= 0");
        }
        Objects.requireNonNull(payloadFingerprint, "payloadFingerprint must not be null");
        Objects.requireNonNull(repaymentReceipt, "repaymentReceipt must not be null");
        Objects.requireNonNull(latestEvent, "latestEvent must not be null");
        Objects.requireNonNull(outboxEvent, "outboxEvent must not be null");
    }
}
