package com.loanmanagement.runtime.disbursement;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Stored idempotency binding guaranteeing at-most-once loan disbursement per key.
 */
public record DisbursementIdempotencyRecord(
        UUID tenantId,
        String idempotencyKey,
        String requestFingerprint,
        DisbursementReceipt receipt,
        Instant recordedAt) {

    public DisbursementIdempotencyRecord {
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey is required");
        Objects.requireNonNull(requestFingerprint, "requestFingerprint is required");
        Objects.requireNonNull(receipt, "receipt is required");
        Objects.requireNonNull(recordedAt, "recordedAt is required");
    }
}
