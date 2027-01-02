package com.loanmanagement.runtime.disbursement.concurrencyguard;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Append-only concurrency contention, lease takeover, and execution journal entry.
 */
public record DisbursementConcurrencyJournalEntry(
        UUID entryId,
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        String outcomeCode,
        long fencingToken,
        long expectedVersion,
        long observedVersion,
        BigDecimal principalAmount,
        String currency,
        String actorRole,
        String correlationId,
        Instant recordedAt
) {
    public static final String OUTCOME_LEASE_TAKEN_OVER = "LEASE_TAKEN_OVER";

    public DisbursementConcurrencyJournalEntry {
        Objects.requireNonNull(entryId, "entryId must not be null");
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
        Objects.requireNonNull(principalAmount, "principalAmount must not be null");
        if (principalAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("principalAmount must be positive");
        }
        principalAmount = principalAmount.setScale(2, RoundingMode.HALF_EVEN);
        if (currency == null || currency.isBlank() || currency.length() != 3) {
            throw new IllegalArgumentException("currency must be a 3-letter ISO code");
        }
        if (actorRole == null || actorRole.isBlank()) {
            throw new IllegalArgumentException("actorRole must not be blank");
        }
        if (correlationId == null || correlationId.isBlank()) {
            throw new IllegalArgumentException("correlationId must not be blank");
        }
        Objects.requireNonNull(recordedAt, "recordedAt must not be null");
    }
}
