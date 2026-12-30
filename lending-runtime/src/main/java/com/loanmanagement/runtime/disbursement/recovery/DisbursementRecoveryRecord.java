package com.loanmanagement.runtime.disbursement.recovery;

import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditReceipt;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant-scoped Control Record state for loan disbursement recovery with idempotency binding
 * and optimistic locking version.
 */
public record DisbursementRecoveryRecord(
        UUID recoveryId,
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        String payloadFingerprint,
        DisbursementRecoveryStatus status,
        int attemptsUsed,
        String downstreamReference,
        DisbursementAuditReceipt disbursementReceipt,
        DisbursementRecoveryDeadLetterRecord deadLetterRecord,
        long version,
        String lastAttemptHash,
        Instant createdAt,
        Instant updatedAt
) {
    public DisbursementRecoveryRecord {
        Objects.requireNonNull(recoveryId, "recoveryId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(payloadFingerprint, "payloadFingerprint must not be null");
        Objects.requireNonNull(status, "status must not be null");
        if (attemptsUsed < 1) {
            throw new IllegalArgumentException("attemptsUsed must be at least 1");
        }
        if (version < 0L) {
            throw new IllegalArgumentException("version must not be negative");
        }
        Objects.requireNonNull(lastAttemptHash, "lastAttemptHash must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
