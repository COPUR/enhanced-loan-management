package com.loanmanagement.runtime.repayment.idempotency;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditReceipt;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant-scoped persistent control record tracking repayment reconciliation idempotency state,
 * canonical payload fingerprint, replay count, retention TTL, lease expiry, and cached receipt.
 */
public record RepaymentIdempotencyRecord(
        UUID recordId,
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        String payloadFingerprint,
        BigDecimal paymentAmount,
        String currency,
        RepaymentIdempotencyStatus status,
        int replayCount,
        long version,
        long lastEventSequence,
        String lastEventHash,
        Instant createdAt,
        Instant updatedAt,
        Instant expiresAt,
        Instant leaseExpiresAt,
        RepaymentAuditReceipt completedReceipt
) {
    private static final int SCALE = 2;

    public RepaymentIdempotencyRecord {
        Objects.requireNonNull(recordId, "recordId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(payloadFingerprint, "payloadFingerprint must not be null");
        Objects.requireNonNull(paymentAmount, "paymentAmount must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(status, "status must not be null");
        if (replayCount < 0) {
            throw new IllegalArgumentException("replayCount must be >= 0");
        }
        if (version < 0L) {
            throw new IllegalArgumentException("version must be >= 0");
        }
        if (lastEventSequence < 0L) {
            throw new IllegalArgumentException("lastEventSequence must be >= 0");
        }
        Objects.requireNonNull(lastEventHash, "lastEventHash must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");
        Objects.requireNonNull(leaseExpiresAt, "leaseExpiresAt must not be null");
        if (!expiresAt.isAfter(createdAt)) {
            throw new IllegalArgumentException("expiresAt must be after createdAt");
        }
        paymentAmount = paymentAmount.setScale(SCALE, RoundingMode.HALF_EVEN);
    }
}
