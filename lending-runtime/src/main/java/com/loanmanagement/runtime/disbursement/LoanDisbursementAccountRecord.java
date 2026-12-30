package com.loanmanagement.runtime.disbursement;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable loan disbursement account snapshot guarded by optimistic locking version.
 */
public record LoanDisbursementAccountRecord(
        UUID tenantId,
        UUID loanId,
        String borrowerAccountRef,
        String currency,
        BigDecimal approvedPrincipal,
        BigDecimal disbursedAmount,
        LoanDisbursementStatus status,
        long version,
        Instant updatedAt) {

    public LoanDisbursementAccountRecord {
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(loanId, "loanId is required");
        if (borrowerAccountRef == null || borrowerAccountRef.isBlank()) {
            throw new IllegalArgumentException("borrowerAccountRef must be non-blank");
        }
        if (currency == null || currency.isBlank()) {
            throw new IllegalArgumentException("currency must be non-blank");
        }
        Objects.requireNonNull(approvedPrincipal, "approvedPrincipal is required");
        if (approvedPrincipal.signum() <= 0) {
            throw new IllegalArgumentException("approvedPrincipal must be strictly positive");
        }
        Objects.requireNonNull(disbursedAmount, "disbursedAmount is required");
        if (disbursedAmount.signum() < 0) {
            throw new IllegalArgumentException("disbursedAmount must be non-negative");
        }
        Objects.requireNonNull(status, "status is required");
        if (version < 0) {
            throw new IllegalArgumentException("version must be non-negative");
        }
        Objects.requireNonNull(updatedAt, "updatedAt is required");

        approvedPrincipal = approvedPrincipal.setScale(2, RoundingMode.HALF_EVEN);
        disbursedAmount = disbursedAmount.setScale(2, RoundingMode.HALF_EVEN);
    }
}
