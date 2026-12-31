package com.loanmanagement.runtime.origination.choreography;

import java.time.Instant;
import java.util.UUID;

/**
 * Transactional Outbox event emitted atomically with every choreography transition.
 */
public record LoanChoreographyOutboxEvent(
        UUID tenantId,
        UUID eventId,
        UUID choreographyId,
        String eventType,
        LoanChoreographyStatus status,
        String correlationId,
        String payloadJson,
        Instant createdAt
) {
    public static final String EVENT_TYPE = "evt.ln.loan.choreography-transitioned.v1";
}
