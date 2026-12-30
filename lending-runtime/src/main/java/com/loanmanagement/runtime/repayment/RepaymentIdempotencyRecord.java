package com.loanmanagement.runtime.repayment;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Stored idempotency binding preventing duplicate repayment application or conflicting reuse.
 */
public record RepaymentIdempotencyRecord(
        UUID tenantId,
        String idempotencyKey,
        String requestFingerprint,
        RepaymentAllocationReceipt receipt,
        Instant recordedAt) {

    public RepaymentIdempotencyRecord {
        Objects.requireNonNull(tenantId, "tenantId is required");
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey must be non-blank");
        }
        if (requestFingerprint == null || requestFingerprint.isBlank()) {
            throw new IllegalArgumentException("requestFingerprint must be non-blank");
        }
        Objects.requireNonNull(receipt, "receipt is required");
        Objects.requireNonNull(recordedAt, "recordedAt is required");
    }
}
