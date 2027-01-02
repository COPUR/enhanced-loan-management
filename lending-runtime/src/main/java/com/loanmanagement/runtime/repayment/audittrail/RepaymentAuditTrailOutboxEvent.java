package com.loanmanagement.runtime.repayment.audittrail;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Transactional outbox event emitted atomically with every ELMS-200 repayment reconciliation
 * audit trail record and checkpoint seal.
 */
public record RepaymentAuditTrailOutboxEvent(
        UUID eventId,
        UUID tenantId,
        UUID loanId,
        String eventType,
        String payloadJson,
        Instant createdAt
) {

    public static final String EVENT_TYPE = "evt.ln.loan.repayment-reconciliation-audit-trail-recorded.v1";

    public RepaymentAuditTrailOutboxEvent {
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        if (eventType == null || eventType.isBlank()) {
            throw new IllegalArgumentException("eventType must not be blank");
        }
        if (payloadJson == null || payloadJson.isBlank()) {
            throw new IllegalArgumentException("payloadJson must not be blank");
        }
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }
}
