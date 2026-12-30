package com.loanmanagement.runtime.disbursement.recovery;

import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditRequest;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Dead-letter quarantine record for loan disbursement requests that failed downstream synchronization.
 */
public record DisbursementRecoveryDeadLetterRecord(
        UUID deadLetterId,
        UUID tenantId,
        UUID recoveryId,
        UUID loanId,
        DisbursementAuditRequest originalRequest,
        DisbursementRecoveryStatus status,
        int attemptsUsed,
        String lastErrorCode,
        String failureReason,
        String downstreamReference,
        Instant createdAt,
        Instant updatedAt
) {
    public DisbursementRecoveryDeadLetterRecord {
        Objects.requireNonNull(deadLetterId, "deadLetterId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(recoveryId, "recoveryId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(originalRequest, "originalRequest must not be null");
        Objects.requireNonNull(status, "status must not be null");
        if (attemptsUsed < 1) {
            throw new IllegalArgumentException("attemptsUsed must be at least 1");
        }
        Objects.requireNonNull(lastErrorCode, "lastErrorCode must not be null");
        Objects.requireNonNull(failureReason, "failureReason must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
