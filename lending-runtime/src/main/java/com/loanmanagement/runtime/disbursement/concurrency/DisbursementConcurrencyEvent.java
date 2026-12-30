package com.loanmanagement.runtime.disbursement.concurrency;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Append-only concurrency audit event capturing every primary execution, idempotent replay,
 * and fail-closed conflict/quota/timeout rejection for a loan disbursement.
 */
public record DisbursementConcurrencyEvent(
        UUID eventId,
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        String outcomeCode,
        long fencingToken,
        long expectedVersion,
        long observedVersion,
        String actorRole,
        String correlationId,
        Instant recordedAt
) {

    public DisbursementConcurrencyEvent {
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(outcomeCode, "outcomeCode must not be null");
        Objects.requireNonNull(actorRole, "actorRole must not be null");
        Objects.requireNonNull(correlationId, "correlationId must not be null");
        Objects.requireNonNull(recordedAt, "recordedAt must not be null");
    }
}
