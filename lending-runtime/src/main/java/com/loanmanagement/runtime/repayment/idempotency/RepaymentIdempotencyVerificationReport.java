package com.loanmanagement.runtime.repayment.idempotency;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Verification report combining tamper-evident idempotency event hash-chain integrity with
 * loan repayment principal-interest schedule balance reconciliation.
 */
public record RepaymentIdempotencyVerificationReport(
        UUID tenantId,
        UUID recordId,
        UUID loanId,
        boolean eventChainIntact,
        boolean ledgerReconciled,
        boolean scheduleBalanced,
        BigDecimal principalVariance,
        BigDecimal interestVariance,
        int totalEvents,
        int replayCount,
        String failureReason
) {
    public RepaymentIdempotencyVerificationReport {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(recordId, "recordId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(principalVariance, "principalVariance must not be null");
        Objects.requireNonNull(interestVariance, "interestVariance must not be null");
        Objects.requireNonNull(failureReason, "failureReason must not be null");
    }
}
