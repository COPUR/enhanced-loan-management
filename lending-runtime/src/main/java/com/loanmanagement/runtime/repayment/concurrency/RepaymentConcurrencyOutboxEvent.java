package com.loanmanagement.runtime.repayment.concurrency;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Single-domain transactional outbox event emitted for every concurrency-guarded repayment execution or replay.
 */
public record RepaymentConcurrencyOutboxEvent(
        UUID eventId,
        UUID tenantId,
        UUID loanId,
        UUID repaymentId,
        String idempotencyKey,
        String eventType,
        String outcomeCode,
        long fencingToken,
        long ledgerVersion,
        BigDecimal principalApplied,
        BigDecimal interestApplied,
        BigDecimal remainingPrincipalAfter,
        BigDecimal remainingInterestAfter,
        String correlationId,
        Instant occurredAt
) {
    public static final String EVENT_TYPE = "evt.ln.loan.repayment-reconciliation-concurrency-recorded.v1";
    private static final int SCALE = 2;

    public RepaymentConcurrencyOutboxEvent {
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(repaymentId, "repaymentId must not be null");
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey must not be blank");
        }
        if (eventType == null || eventType.isBlank()) {
            throw new IllegalArgumentException("eventType must not be blank");
        }
        if (outcomeCode == null || outcomeCode.isBlank()) {
            throw new IllegalArgumentException("outcomeCode must not be blank");
        }
        if (fencingToken < 1L) {
            throw new IllegalArgumentException("fencingToken must be >= 1");
        }
        if (ledgerVersion < 0L) {
            throw new IllegalArgumentException("ledgerVersion must be >= 0");
        }
        Objects.requireNonNull(principalApplied, "principalApplied must not be null");
        Objects.requireNonNull(interestApplied, "interestApplied must not be null");
        Objects.requireNonNull(remainingPrincipalAfter, "remainingPrincipalAfter must not be null");
        Objects.requireNonNull(remainingInterestAfter, "remainingInterestAfter must not be null");
        if (correlationId == null || correlationId.isBlank()) {
            throw new IllegalArgumentException("correlationId must not be blank");
        }
        Objects.requireNonNull(occurredAt, "occurredAt must not be null");

        principalApplied = principalApplied.setScale(SCALE, RoundingMode.HALF_EVEN);
        interestApplied = interestApplied.setScale(SCALE, RoundingMode.HALF_EVEN);
        remainingPrincipalAfter = remainingPrincipalAfter.setScale(SCALE, RoundingMode.HALF_EVEN);
        remainingInterestAfter = remainingInterestAfter.setScale(SCALE, RoundingMode.HALF_EVEN);
    }
}
