package com.loanmanagement.runtime.disbursement;

import java.util.Objects;

/**
 * Stored idempotency record binding a tenant-scoped idempotency key to its payload hash and receipt.
 */
public record IdempotencyRecord(
        String idempotencyKey,
        String payloadFingerprint,
        DisbursementReceipt receipt
) {
    public IdempotencyRecord {
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(payloadFingerprint, "payloadFingerprint must not be null");
        Objects.requireNonNull(receipt, "receipt must not be null");
    }
}
