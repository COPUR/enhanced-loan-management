package com.loanmanagement.runtime.repayment.audittrail;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;
import java.util.UUID;

/**
 * End-to-end forensic verification report for a loan's repayment reconciliation audit trail,
 * covering hash-chain integrity, before/after snapshot continuity, checkpoint roots, and
 * schedule/ledger balance conservation.
 */
public record RepaymentAuditTrailVerificationReport(
        UUID tenantId,
        UUID loanId,
        int totalRecords,
        int totalCheckpoints,
        long sealedUpToSequence,
        boolean chainIntact,
        boolean snapshotContinuityIntact,
        boolean checkpointsIntact,
        boolean scheduleBalanced,
        boolean ledgerReconciled,
        BigDecimal principalVariance,
        BigDecimal interestVariance,
        String failureReason
) {

    public RepaymentAuditTrailVerificationReport {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        principalVariance = Objects.requireNonNull(principalVariance, "principalVariance must not be null")
                .setScale(2, RoundingMode.HALF_EVEN);
        interestVariance = Objects.requireNonNull(interestVariance, "interestVariance must not be null")
                .setScale(2, RoundingMode.HALF_EVEN);
        failureReason = failureReason == null ? "" : failureReason;
    }

    public boolean fullyVerified() {
        return totalRecords > 0
                && chainIntact
                && snapshotContinuityIntact
                && checkpointsIntact
                && scheduleBalanced
                && ledgerReconciled
                && principalVariance.signum() == 0
                && interestVariance.signum() == 0;
    }
}
