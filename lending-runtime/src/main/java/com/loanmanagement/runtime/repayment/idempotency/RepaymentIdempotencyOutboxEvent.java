package com.loanmanagement.runtime.repayment.idempotency;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Transactional outbox event persisted atomically alongside repayment reconciliation idempotency transitions.
 */
public record RepaymentIdempotencyOutboxEvent(
        UUID eventId,
        UUID tenantId,
        UUID recordId,
        UUID loanId,
        String eventType,
        String payloadJson,
        Instant createdAt
) {
    public static final String EVENT_TYPE = "evt.ln.loan.repayment-reconciliation-idempotency-recorded.v1";

    public RepaymentIdempotencyOutboxEvent {
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(recordId, "recordId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(eventType, "eventType must not be null");
        Objects.requireNonNull(payloadJson, "payloadJson must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }
}
