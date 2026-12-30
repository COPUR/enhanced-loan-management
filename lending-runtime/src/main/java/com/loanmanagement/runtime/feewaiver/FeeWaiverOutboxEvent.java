package com.loanmanagement.runtime.feewaiver;

import java.time.Instant;
import java.util.UUID;

public record FeeWaiverOutboxEvent(
        UUID eventId,
        UUID tenantId,
        String aggregateId,
        String eventType,
        String idempotencyKey,
        String payloadJson,
        Instant createdAt) {
}
