package com.loanmanagement.runtime.repayment.concurrency;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Append-only concurrency contention and allocation event recorded for every repayment attempt.
 */
public record RepaymentConcurrencyEvent(
        UUID eventId,
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        String outcomeCode,
        long fencingToken,
        long expectedVersion,
        long observedVersion,
        BigDecimal paymentAmount,
        BigDecimal principalApplied,
        BigDecimal interestApplied,
        BigDecimal remainingPrincipalAfter,
        BigDecimal remainingInterestAfter,
        String actorRole,
        String correlationId,
        Instant recordedAt
) {
    private static final int SCALE = 2;

    public RepaymentConcurrencyEvent {
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey must not be blank");
        }
        if (outcomeCode == null || outcomeCode.isBlank()) {
            throw new IllegalArgumentException("outcomeCode must not be blank");
        }
        if (fencingToken < 0L) {
            throw new IllegalArgumentException("fencingToken must be >= 0");
        }
        if (expectedVersion < 0L) {
            throw new IllegalArgumentException("expectedVersion must be >= 0");
        }
        if (observedVersion < -1L) {
            throw new IllegalArgumentException("observedVersion must be >= -1");
        }
        Objects.requireNonNull(paymentAmount, "paymentAmount must not be null");
        Objects.requireNonNull(principalApplied, "principalApplied must not be null");
        Objects.requireNonNull(interestApplied, "interestApplied must not be null");
        Objects.requireNonNull(remainingPrincipalAfter, "remainingPrincipalAfter must not be null");
        Objects.requireNonNull(remainingInterestAfter, "remainingInterestAfter must not be null");
        if (actorRole == null || actorRole.isBlank()) {
            throw new IllegalArgumentException("actorRole must not be blank");
        }
        if (correlationId == null || correlationId.isBlank()) {
            throw new IllegalArgumentException("correlationId must not be blank");
        }
        Objects.requireNonNull(recordedAt, "recordedAt must not be null");

        paymentAmount = paymentAmount.setScale(SCALE, RoundingMode.HALF_EVEN);
        principalApplied = principalApplied.setScale(SCALE, RoundingMode.HALF_EVEN);
        interestApplied = interestApplied.setScale(SCALE, RoundingMode.HALF_EVEN);
        remainingPrincipalAfter = remainingPrincipalAfter.setScale(SCALE, RoundingMode.HALF_EVEN);
        remainingInterestAfter = remainingInterestAfter.setScale(SCALE, RoundingMode.HALF_EVEN);
    }
}
