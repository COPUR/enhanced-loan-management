package com.loanmanagement.runtime.repayment.concurrency;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditVerificationReport;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;
import java.util.UUID;

/**
 * Read-only concurrency safety and principal-interest balance conservation report for a tenant loan.
 */
public record RepaymentConcurrencyReport(
        UUID tenantId,
        UUID loanId,
        long highestFencingToken,
        int primaryExecutions,
        int idempotentReplays,
        int rejectedConflicts,
        RepaymentAuditVerificationReport ledgerReconciliation,
        BigDecimal principalVariance,
        BigDecimal interestVariance,
        boolean scheduleBalanced,
        boolean concurrencySafe
) {
    private static final int SCALE = 2;

    public RepaymentConcurrencyReport {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(ledgerReconciliation, "ledgerReconciliation must not be null");
        Objects.requireNonNull(principalVariance, "principalVariance must not be null");
        Objects.requireNonNull(interestVariance, "interestVariance must not be null");
        principalVariance = principalVariance.setScale(SCALE, RoundingMode.HALF_EVEN);
        interestVariance = interestVariance.setScale(SCALE, RoundingMode.HALF_EVEN);
    }
}
