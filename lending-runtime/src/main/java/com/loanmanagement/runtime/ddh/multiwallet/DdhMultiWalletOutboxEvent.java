package com.loanmanagement.runtime.ddh.multiwallet;

import java.time.Instant;
import java.util.UUID;

/**
 * Transactional Outbox event emitted atomically with every Digital Dirham multi-wallet state transition.
 */
public record DdhMultiWalletOutboxEvent(
        UUID tenantId,
        UUID eventId,
        UUID holderId,
        UUID walletId,
        String eventType,
        String payloadJson,
        String correlationId,
        Instant occurredAt
) {
    public static final String EVENT_TYPE = "evt.ddh.multi-wallet.transitioned.v1";
}
