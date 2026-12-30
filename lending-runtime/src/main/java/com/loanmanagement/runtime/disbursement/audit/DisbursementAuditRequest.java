package com.loanmanagement.runtime.disbursement.audit;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Command to execute or replay an audited loan disbursement under a tenant-scoped idempotency key.
 */
public record DisbursementAuditRequest(
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        BigDecimal principalAmount,
        String currency,
        String actorRole,
        String correlationId,
        long expectedVersion
) {
    public DisbursementAuditRequest {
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
        if (actorRole == null || actorRole.isBlank()) {
            throw new IllegalArgumentException("actorRole must not be blank");
        }
        if (correlationId == null || correlationId.isBlank()) {
            throw new IllegalArgumentException("correlationId must not be blank");
        }
        if (expectedVersion < 0L) {
            throw new IllegalArgumentException("expectedVersion must not be negative");
        }
    }
}
