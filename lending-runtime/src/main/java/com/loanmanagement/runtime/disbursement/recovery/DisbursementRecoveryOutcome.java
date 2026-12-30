package com.loanmanagement.runtime.disbursement.recovery;

import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditReceipt;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Result returned for an executed, replayed, dead-lettered, or compensated loan disbursement recovery command.
 */
public record DisbursementRecoveryOutcome(
        UUID recoveryId,
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        DisbursementRecoveryStatus status,
        int attemptsUsed,
        boolean replayed,
        String downstreamReference,
        DisbursementAuditReceipt disbursementReceipt,
        DisbursementRecoveryDeadLetterRecord deadLetterRecord,
        List<DisbursementRecoveryAttempt> attempts,
        DisbursementRecoveryOutboxEvent outboxEvent
) {
    public DisbursementRecoveryOutcome {
        Objects.requireNonNull(recoveryId, "recoveryId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(attempts, "attempts must not be null");
        attempts = List.copyOf(attempts);
    }
}
