package com.loanmanagement.runtime.disbursement.recovery;

import java.util.Objects;
import java.util.UUID;

/**
 * Read-only verification report for a loan disbursement recovery attempt hash chain and ledger reconciliation.
 */
public record DisbursementRecoveryVerificationReport(
        UUID tenantId,
        UUID recoveryId,
        UUID loanId,
        DisbursementRecoveryStatus status,
        int totalAttempts,
        boolean attemptChainIntact,
        boolean ledgerReconciled,
        String brokenReason
) {
    public DisbursementRecoveryVerificationReport {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(recoveryId, "recoveryId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(brokenReason, "brokenReason must not be null");
    }
}
