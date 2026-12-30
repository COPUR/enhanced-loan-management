package com.loanmanagement.runtime.disbursement;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Validated request to disburse an approved loan exactly once under an idempotency key.
 */
public record DisbursementRequest(
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        String borrowerAccountRef,
        BigDecimal amount,
        String currency,
        long expectedVersion,
        Instant requestedAt) {

    public DisbursementRequest {
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(loanId, "loanId is required");
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey must be non-blank");
        }
        if (borrowerAccountRef == null || borrowerAccountRef.isBlank()) {
            throw new IllegalArgumentException("borrowerAccountRef must be non-blank");
        }
        Objects.requireNonNull(amount, "amount is required");
        if (amount.signum() <= 0) {
            throw new IllegalArgumentException("amount must be strictly positive");
        }
        if (currency == null || currency.isBlank()) {
            throw new IllegalArgumentException("currency must be non-blank");
        }
        if (expectedVersion < 0) {
            throw new IllegalArgumentException("expectedVersion must be non-negative");
        }
        Objects.requireNonNull(requestedAt, "requestedAt is required");
        amount = amount.setScale(2, RoundingMode.HALF_EVEN);
    }

    public String canonicalFingerprint() {
        return tenantId
                + "|" + loanId
                + "|" + borrowerAccountRef.trim()
                + "|" + amount.setScale(2, RoundingMode.HALF_EVEN).toPlainString()
                + "|" + currency.toUpperCase(Locale.ROOT);
    }
}
