package com.loanmanagement.runtime.repayment.audit;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Result of executing or replaying an audited loan repayment allocation.
 */
public record RepaymentAuditReceipt(
        UUID repaymentId,
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        BigDecimal paymentAmount,
        BigDecimal principalApplied,
        BigDecimal interestApplied,
        BigDecimal remainingPrincipalAfter,
        BigDecimal remainingInterestAfter,
        String currency,
        RepaymentLedgerStatus loanStatusAfter,
        long newVersion,
        boolean replayed,
        RepaymentAuditEntry auditEntry,
        RepaymentAuditOutboxEvent outboxEvent
) {
    public RepaymentAuditReceipt {
        Objects.requireNonNull(repaymentId, "repaymentId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(paymentAmount, "paymentAmount must not be null");
        Objects.requireNonNull(principalApplied, "principalApplied must not be null");
        Objects.requireNonNull(interestApplied, "interestApplied must not be null");
        Objects.requireNonNull(remainingPrincipalAfter, "remainingPrincipalAfter must not be null");
        Objects.requireNonNull(remainingInterestAfter, "remainingInterestAfter must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(loanStatusAfter, "loanStatusAfter must not be null");
        Objects.requireNonNull(auditEntry, "auditEntry must not be null");
        Objects.requireNonNull(outboxEvent, "outboxEvent must not be null");
    }

    public RepaymentAuditReceipt asReplayed(
            long replayVersion,
            RepaymentAuditEntry replayEntry,
            RepaymentAuditOutboxEvent replayOutbox
    ) {
        return new RepaymentAuditReceipt(
                repaymentId,
                tenantId,
                loanId,
                idempotencyKey,
                paymentAmount,
                principalApplied,
                interestApplied,
                remainingPrincipalAfter,
                remainingInterestAfter,
                currency,
                loanStatusAfter,
                replayVersion,
                true,
                replayEntry,
                replayOutbox
        );
    }
}
