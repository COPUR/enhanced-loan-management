package com.loanmanagement.runtime.repayment.concurrency;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Atomic transactional outbox event emitted for concurrent loan repayment reconciliation transitions.
 */
public record RepaymentConcurrencyOutboxEvent(
        UUID outboxId,
        UUID tenantId,
        UUID concurrencyId,
        UUID loanId,
        String eventType,
        String payloadJson,
        Instant createdAt
) {

    public static final String EVENT_TYPE = "evt.ln.loan.repayment-reconciliation-concurrency-recorded.v1";

    public RepaymentConcurrencyOutboxEvent {
        Objects.requireNonNull(outboxId, "outboxId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(concurrencyId, "concurrencyId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(eventType, "eventType must not be null");
        Objects.requireNonNull(payloadJson, "payloadJson must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }
}
