package com.loanmanagement.runtime.repayment.concurrency;

import java.util.Objects;
import java.util.UUID;

/**
 * Read-only integrity verification report for concurrent loan repayment reconciliation.
 */
public record RepaymentConcurrencyVerificationReport(
        UUID tenantId,
        UUID loanId,
        boolean eventChainIntact,
        boolean ledgerReconciled,
        int totalEvents,
        int committedCount,
        int replayedCount,
        int conflictCount,
        String brokenReason
) {

    public RepaymentConcurrencyVerificationReport {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(brokenReason, "brokenReason must not be null");
    }
}
