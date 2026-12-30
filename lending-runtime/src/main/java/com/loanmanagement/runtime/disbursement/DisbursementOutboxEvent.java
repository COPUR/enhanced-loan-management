package com.loanmanagement.runtime.disbursement;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Transactional outbox event persisted atomically with loan disbursement state.
 */
public record DisbursementOutboxEvent(
        UUID eventId,
        UUID tenantId,
        UUID loanId,
        String eventType,
        String payloadJson,
        Instant occurredAt
) {
    public static final String EVENT_TYPE = "evt.ln.loan.disbursed.v1";

    public DisbursementOutboxEvent {
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(eventType, "eventType must not be null");
        Objects.requireNonNull(payloadJson, "payloadJson must not be null");
        Objects.requireNonNull(occurredAt, "occurredAt must not be null");
    }
}
