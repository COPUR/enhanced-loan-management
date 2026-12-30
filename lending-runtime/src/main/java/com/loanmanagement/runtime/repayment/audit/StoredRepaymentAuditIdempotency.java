package com.loanmanagement.runtime.repayment.audit;

import java.util.Objects;

/**
 * Stored tenant-scoped idempotency binding linking an idempotency key to its payload fingerprint and original receipt.
 */
public record StoredRepaymentAuditIdempotency(
        String idempotencyKey,
        String payloadFingerprint,
        RepaymentAuditReceipt originalReceipt
) {
    public StoredRepaymentAuditIdempotency {
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(payloadFingerprint, "payloadFingerprint must not be null");
        Objects.requireNonNull(originalReceipt, "originalReceipt must not be null");
    }
}
