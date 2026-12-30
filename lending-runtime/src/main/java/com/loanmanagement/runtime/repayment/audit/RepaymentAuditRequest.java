package com.loanmanagement.runtime.repayment.audit;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Command payload for executing an idempotent, reconciled, and audited loan repayment allocation.
 */
public record RepaymentAuditRequest(
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        BigDecimal paymentAmount,
        String currency,
        String actorRole,
        String correlationId,
        long expectedVersion
) {
    public RepaymentAuditRequest {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey must not be blank");
        }
        if (paymentAmount == null || paymentAmount.signum() <= 0) {
            throw new IllegalArgumentException("paymentAmount must be strictly positive");
        }
        if (currency == null || currency.isBlank() || currency.length() != 3) {
            throw new IllegalArgumentException("currency must be a 3-letter ISO code");
        }
        if (actorRole == null || actorRole.isBlank()) {
            throw new IllegalArgumentException("actorRole must not be blank");
        }
        if (correlationId == null || correlationId.isBlank()) {
            throw new IllegalArgumentException("correlationId must not be blank");
        }
        if (expectedVersion < 0L) {
            throw new IllegalArgumentException("expectedVersion must be >= 0");
        }
    }
}
