package com.loanmanagement.runtime.repayment.audit;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Transactional outbox event persisted atomically with every loan repayment reconciliation audit transition.
 */
public record RepaymentAuditOutboxEvent(
        UUID eventId,
        UUID tenantId,
        UUID loanId,
        String eventType,
        String payloadJson,
        Instant createdAt
) {
    public static final String EVENT_TYPE = "evt.ln.loan.repayment-reconciliation-audit-recorded.v1";

    public RepaymentAuditOutboxEvent {
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(eventType, "eventType must not be null");
        Objects.requireNonNull(payloadJson, "payloadJson must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }
}
