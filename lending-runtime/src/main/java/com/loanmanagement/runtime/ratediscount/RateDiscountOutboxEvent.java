package com.loanmanagement.runtime.ratediscount;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Transactional outbox event emitted atomically with a salary transfer rate discount update.
 */
public record RateDiscountOutboxEvent(
        UUID eventId,
        UUID tenantId,
        UUID loanId,
        String eventType,
        String payloadJson,
        Instant occurredAt
) {
    public static final String EVENT_TYPE = "evt.ln.loan.rate-discount-applied.v1";

    public RateDiscountOutboxEvent {
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(eventType, "eventType must not be null");
        Objects.requireNonNull(payloadJson, "payloadJson must not be null");
        Objects.requireNonNull(occurredAt, "occurredAt must not be null");
    }
}
