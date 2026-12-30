package com.loanmanagement.runtime.repayment.recovery;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditReceipt;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Result returned by repayment reconciliation recovery, dead-letter replay, or compensation operations.
 */
public record RepaymentRecoveryOutcome(
        UUID recoveryId,
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        RepaymentRecoveryStatus status,
        int attemptsUsed,
        boolean replayed,
        String downstreamReference,
        RepaymentAuditReceipt repaymentReceipt,
        RepaymentRecoveryDeadLetterRecord deadLetterRecord,
        List<RepaymentRecoveryAttempt> attempts,
        RepaymentRecoveryOutboxEvent outboxEvent
) {
    public RepaymentRecoveryOutcome {
        Objects.requireNonNull(recoveryId, "recoveryId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(attempts, "attempts must not be null");
        attempts = List.copyOf(attempts);
    }
}
