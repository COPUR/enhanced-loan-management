package com.loanmanagement.runtime.repayment;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Auditable receipt returned for an executed or idempotently replayed repayment allocation.
 */
public record RepaymentAllocationReceipt(
        UUID repaymentId,
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        BigDecimal paymentAmount,
        BigDecimal interestAllocated,
        BigDecimal principalAllocated,
        BigDecimal remainingPrincipal,
        BigDecimal remainingAccruedInterest,
        String currency,
        RepaymentScheduleStatus status,
        long newVersion,
        boolean replayed,
        RepaymentOutboxEvent outboxEvent
) {
    public RepaymentAllocationReceipt {
        Objects.requireNonNull(repaymentId, "repaymentId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(paymentAmount, "paymentAmount must not be null");
        Objects.requireNonNull(interestAllocated, "interestAllocated must not be null");
        Objects.requireNonNull(principalAllocated, "principalAllocated must not be null");
        Objects.requireNonNull(remainingPrincipal, "remainingPrincipal must not be null");
        Objects.requireNonNull(remainingAccruedInterest, "remainingAccruedInterest must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(outboxEvent, "outboxEvent must not be null");
    }

    public RepaymentAllocationReceipt asReplayed() {
        return new RepaymentAllocationReceipt(
                repaymentId,
                tenantId,
                loanId,
                idempotencyKey,
                paymentAmount,
                interestAllocated,
                principalAllocated,
                remainingPrincipal,
                remainingAccruedInterest,
                currency,
                status,
                newVersion,
                true,
                outboxEvent
        );
    }
}
