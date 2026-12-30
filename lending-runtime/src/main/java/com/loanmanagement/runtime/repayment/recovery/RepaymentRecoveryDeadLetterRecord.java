package com.loanmanagement.runtime.repayment.recovery;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant-scoped dead-letter record quarantining an exhausted, circuit-open, or permanently rejected
 * repayment synchronization request without mutating the loan ledger.
 */
public record RepaymentRecoveryDeadLetterRecord(
        UUID deadLetterId,
        UUID tenantId,
        UUID recoveryId,
        UUID loanId,
        RepaymentAuditRequest originalRequest,
        RepaymentRecoveryStatus status,
        int attemptsUsed,
        String lastErrorCode,
        String failureReason,
        String downstreamReference,
        Instant createdAt,
        Instant updatedAt
) {
    public RepaymentRecoveryDeadLetterRecord {
        Objects.requireNonNull(deadLetterId, "deadLetterId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(recoveryId, "recoveryId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(originalRequest, "originalRequest must not be null");
        Objects.requireNonNull(status, "status must not be null");
        if (attemptsUsed < 1) {
            throw new IllegalArgumentException("attemptsUsed must be >= 1");
        }
        Objects.requireNonNull(lastErrorCode, "lastErrorCode must not be null");
        Objects.requireNonNull(failureReason, "failureReason must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
