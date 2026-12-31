package com.loanmanagement.runtime.ddh.symbol;

import java.time.Instant;
import java.util.UUID;

/**
 * Transactional Outbox event published atomically with each statement transition.
 */
public record DdhSymbolOutboxEvent(
        UUID tenantId,
        UUID eventId,
        UUID holderId,
        UUID statementId,
        String eventType,
        String payloadJson,
        String correlationId,
        Instant occurredAt
) {
    public static final String EVENT_TYPE = "evt.ddh.symbol-statement.transitioned.v1";
}
