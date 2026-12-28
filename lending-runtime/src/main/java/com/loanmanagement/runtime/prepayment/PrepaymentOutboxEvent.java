package com.loanmanagement.runtime.prepayment;

import java.time.Instant;
import java.util.UUID;

public record PrepaymentOutboxEvent(
        UUID eventId,
        UUID tenantId,
        String aggregateId,
        String eventType,
        String idempotencyKey,
        String payloadJson,
        Instant createdAt) {
}
