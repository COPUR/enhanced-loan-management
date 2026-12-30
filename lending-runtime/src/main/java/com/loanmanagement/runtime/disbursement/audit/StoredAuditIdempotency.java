package com.loanmanagement.runtime.disbursement.audit;

import java.util.Objects;

/**
 * Stored tenant-scoped idempotency record binding an idempotency key to its payload fingerprint and original receipt.
 */
public record StoredAuditIdempotency(
        String idempotencyKey,
        String payloadFingerprint,
        DisbursementAuditReceipt originalReceipt
) {
    public StoredAuditIdempotency {
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(payloadFingerprint, "payloadFingerprint must not be null");
        Objects.requireNonNull(originalReceipt, "originalReceipt must not be null");
    }
}
