package com.loanmanagement.runtime.repayment;

import java.util.Objects;

/**
 * Stored idempotency record binding a tenant-scoped idempotency key to payload hash and receipt.
 */
public record RepaymentIdempotencyRecord(
        String idempotencyKey,
        String payloadFingerprint,
        RepaymentAllocationReceipt receipt
) {
    public RepaymentIdempotencyRecord {
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(payloadFingerprint, "payloadFingerprint must not be null");
        Objects.requireNonNull(receipt, "receipt must not be null");
    }
}
