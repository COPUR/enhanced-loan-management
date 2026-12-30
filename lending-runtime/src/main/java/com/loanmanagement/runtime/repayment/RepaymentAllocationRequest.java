package com.loanmanagement.runtime.repayment;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Command to allocate a loan repayment across accrued interest and principal under an idempotency key.
 */
public record RepaymentAllocationRequest(
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        BigDecimal paymentAmount,
        String currency,
        long expectedVersion
) {
    public RepaymentAllocationRequest {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey must not be blank");
        }
        Objects.requireNonNull(paymentAmount, "paymentAmount must not be null");
        if (paymentAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("paymentAmount must be positive");
        }
        if (currency == null || currency.isBlank() || currency.length() != 3) {
            throw new IllegalArgumentException("currency must be a 3-letter ISO code");
        }
    }
}
