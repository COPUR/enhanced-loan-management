package com.loanmanagement.runtime.disbursement.recovery;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Transactional outbox event emitted atomically with loan disbursement recovery state changes.
 */
public record DisbursementRecoveryOutboxEvent(
        UUID eventId,
        UUID tenantId,
        UUID recoveryId,
        UUID loanId,
        String eventType,
        String payloadJson,
        Instant createdAt
) {
    public static final String EVENT_TYPE = "evt.ln.loan.disbursement-recovery-recorded.v1";

    public DisbursementRecoveryOutboxEvent {
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(recoveryId, "recoveryId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(eventType, "eventType must not be null");
        Objects.requireNonNull(payloadJson, "payloadJson must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }
}
