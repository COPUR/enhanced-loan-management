package com.loanmanagement.runtime.repayment.recovery;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditReceipt;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant-scoped persisted recovery state binding an idempotency key to its recovery lifecycle.
 */
public record RepaymentRecoveryRecord(
        UUID recoveryId,
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        String payloadFingerprint,
        RepaymentRecoveryStatus status,
        int attemptsUsed,
        String downstreamReference,
        RepaymentAuditReceipt repaymentReceipt,
        RepaymentRecoveryDeadLetterRecord deadLetterRecord,
        long version,
        String lastAttemptHash,
        Instant createdAt,
        Instant updatedAt
) {
    public RepaymentRecoveryRecord {
        Objects.requireNonNull(recoveryId, "recoveryId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(payloadFingerprint, "payloadFingerprint must not be null");
        Objects.requireNonNull(status, "status must not be null");
        if (attemptsUsed < 1) {
            throw new IllegalArgumentException("attemptsUsed must be >= 1");
        }
        if (version < 0L) {
            throw new IllegalArgumentException("version must be >= 0");
        }
        Objects.requireNonNull(lastAttemptHash, "lastAttemptHash must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
