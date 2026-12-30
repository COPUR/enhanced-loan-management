package com.loanmanagement.runtime.repayment;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Auditable receipt returned after atomic repayment allocation and reconciliation.
 */
public record RepaymentAllocationReceipt(
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        BigDecimal totalApplied,
        BigDecimal interestApplied,
        BigDecimal principalApplied,
        BigDecimal remainingPrincipalAfter,
        BigDecimal remainingInterestAfter,
        RepaymentScheduleStatus statusAfter,
        long versionAfter,
        boolean idempotentReplay,
        UUID outboxEventId,
        ScheduleReconciliationReport reconciliationReport) {

    public RepaymentAllocationReceipt {
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(loanId, "loanId is required");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey is required");
        Objects.requireNonNull(totalApplied, "totalApplied is required");
        Objects.requireNonNull(interestApplied, "interestApplied is required");
        Objects.requireNonNull(principalApplied, "principalApplied is required");
        Objects.requireNonNull(remainingPrincipalAfter, "remainingPrincipalAfter is required");
        Objects.requireNonNull(remainingInterestAfter, "remainingInterestAfter is required");
        Objects.requireNonNull(statusAfter, "statusAfter is required");
        Objects.requireNonNull(outboxEventId, "outboxEventId is required");
        Objects.requireNonNull(reconciliationReport, "reconciliationReport is required");
    }

    public RepaymentAllocationReceipt asReplay() {
        return new RepaymentAllocationReceipt(
                tenantId,
                loanId,
                idempotencyKey,
                totalApplied,
                interestApplied,
                principalApplied,
                remainingPrincipalAfter,
                remainingInterestAfter,
                statusAfter,
                versionAfter,
                true,
                outboxEventId,
                reconciliationReport);
    }
}
