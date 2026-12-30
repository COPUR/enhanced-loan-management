package com.loanmanagement.runtime.repayment;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Transactional outbox event persisted atomically with reconciled loan repayment mutations.
 */
public record RepaymentOutboxEvent(
        UUID eventId,
        UUID tenantId,
        UUID loanId,
        String eventType,
        String idempotencyKey,
        String payloadJson,
        Instant createdAt) {

    public static final String EVENT_TYPE_REPAYMENT_RECONCILED = "evt.ln.loan.repayment-reconciled.v1";

    public RepaymentOutboxEvent {
        Objects.requireNonNull(eventId, "eventId is required");
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(loanId, "loanId is required");
        if (eventType == null || eventType.isBlank()) {
            throw new IllegalArgumentException("eventType must be non-blank");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey must be non-blank");
        }
        if (payloadJson == null || payloadJson.isBlank()) {
            throw new IllegalArgumentException("payloadJson must be non-blank");
        }
        Objects.requireNonNull(createdAt, "createdAt is required");
    }
}
