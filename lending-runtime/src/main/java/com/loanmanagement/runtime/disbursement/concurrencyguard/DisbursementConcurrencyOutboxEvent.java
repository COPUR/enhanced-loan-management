package com.loanmanagement.runtime.disbursement.concurrencyguard;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Single-domain transactional outbox event emitted atomically on guarded concurrent
 * loan disbursement execution or idempotent replay.
 */
public record DisbursementConcurrencyOutboxEvent(
        UUID eventId,
        UUID tenantId,
        UUID loanId,
        UUID disbursementId,
        String idempotencyKey,
        long fencingToken,
        String outcomeCode,
        BigDecimal principalAmount,
        String currency,
        String eventType,
        Instant createdAt
) {
    public static final String EVENT_TYPE = "evt.ln.loan.disbursement-concurrency-committed.v1";

    public DisbursementConcurrencyOutboxEvent {
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(disbursementId, "disbursementId must not be null");
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey must not be blank");
        }
        if (fencingToken < 1L) {
            throw new IllegalArgumentException("fencingToken must be >= 1");
        }
        if (outcomeCode == null || outcomeCode.isBlank()) {
            throw new IllegalArgumentException("outcomeCode must not be blank");
        }
        Objects.requireNonNull(principalAmount, "principalAmount must not be null");
        if (principalAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("principalAmount must be positive");
        }
        principalAmount = principalAmount.setScale(2, RoundingMode.HALF_EVEN);
        if (currency == null || currency.isBlank() || currency.length() != 3) {
            throw new IllegalArgumentException("currency must be a 3-letter ISO code");
        }
        if (eventType == null || eventType.isBlank()) {
            throw new IllegalArgumentException("eventType must not be blank");
        }
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }
}
