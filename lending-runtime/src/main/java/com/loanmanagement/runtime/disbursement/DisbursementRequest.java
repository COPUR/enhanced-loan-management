package com.loanmanagement.runtime.disbursement;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Command to disburse an approved loan principal under an idempotency key.
 */
public record DisbursementRequest(
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        BigDecimal principalAmount,
        String currency,
        String borrowerAccountId,
        String sourceTreasuryAccountId,
        long expectedVersion
) {
    public DisbursementRequest {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey must not be blank");
        }
        Objects.requireNonNull(principalAmount, "principalAmount must not be null");
        if (principalAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("principalAmount must be positive");
        }
        if (currency == null || currency.isBlank() || currency.length() != 3) {
            throw new IllegalArgumentException("currency must be a 3-letter ISO code");
        }
        if (borrowerAccountId == null || borrowerAccountId.isBlank()) {
            throw new IllegalArgumentException("borrowerAccountId must not be blank");
        }
        if (sourceTreasuryAccountId == null || sourceTreasuryAccountId.isBlank()) {
            throw new IllegalArgumentException("sourceTreasuryAccountId must not be blank");
        }
    }
}
