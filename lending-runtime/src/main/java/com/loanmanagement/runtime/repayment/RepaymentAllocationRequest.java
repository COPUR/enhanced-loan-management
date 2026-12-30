package com.loanmanagement.runtime.repayment;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Validated request to allocate a loan repayment against an active schedule.
 */
public record RepaymentAllocationRequest(
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        BigDecimal paymentAmount,
        String currency,
        long expectedVersion,
        Instant requestedAt) {

    public RepaymentAllocationRequest {
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(loanId, "loanId is required");
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey must be non-blank");
        }
        Objects.requireNonNull(paymentAmount, "paymentAmount is required");
        if (paymentAmount.signum() <= 0) {
            throw new IllegalArgumentException("paymentAmount must be strictly positive");
        }
        if (currency == null || currency.isBlank()) {
            throw new IllegalArgumentException("currency must be non-blank");
        }
        if (expectedVersion < 0) {
            throw new IllegalArgumentException("expectedVersion must be non-negative");
        }
        Objects.requireNonNull(requestedAt, "requestedAt is required");
        paymentAmount = paymentAmount.setScale(2, RoundingMode.HALF_EVEN);
    }

    public String canonicalFingerprint() {
        return tenantId
                + "|" + loanId
                + "|" + paymentAmount.setScale(2, RoundingMode.HALF_EVEN).toPlainString()
                + "|" + currency.toUpperCase(Locale.ROOT);
    }
}
