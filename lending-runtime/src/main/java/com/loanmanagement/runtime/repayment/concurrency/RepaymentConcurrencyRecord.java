package com.loanmanagement.runtime.repayment.concurrency;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditReceipt;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant-scoped concurrency coordination record binding an idempotency key to its canonical repayment receipt.
 */
public record RepaymentConcurrencyRecord(
        UUID concurrencyId,
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        String payloadFingerprint,
        RepaymentConcurrencyStatus status,
        int versionRetriesUsed,
        RepaymentAuditReceipt canonicalReceipt,
        Instant createdAt
) {

    public RepaymentConcurrencyRecord {
        Objects.requireNonNull(concurrencyId, "concurrencyId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(payloadFingerprint, "payloadFingerprint must not be null");
        Objects.requireNonNull(status, "status must not be null");
        if (versionRetriesUsed < 0) {
            throw new IllegalArgumentException("versionRetriesUsed must be >= 0");
        }
        Objects.requireNonNull(canonicalReceipt, "canonicalReceipt must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }
}
