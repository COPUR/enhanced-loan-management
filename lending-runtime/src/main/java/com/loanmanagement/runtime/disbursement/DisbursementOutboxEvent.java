package com.loanmanagement.runtime.disbursement;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Transactional outbox event persisted atomically with reconciled loan disbursements.
 */
public record DisbursementOutboxEvent(
        UUID eventId,
        UUID tenantId,
        UUID loanId,
        String eventType,
        String idempotencyKey,
        String payloadJson,
        Instant createdAt) {

    public static final String EVENT_TYPE_DISBURSEMENT_RECONCILED = "evt.ln.loan.disbursement-reconciled.v1";

    public DisbursementOutboxEvent {
        Objects.requireNonNull(eventId, "eventId is required");
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(loanId, "loanId is required");
        Objects.requireNonNull(eventType, "eventType is required");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey is required");
        Objects.requireNonNull(payloadJson, "payloadJson is required");
        Objects.requireNonNull(createdAt, "createdAt is required");
    }
}
