package com.loanmanagement.runtime.repayment.recovery;

import java.util.Objects;
import java.util.UUID;

/**
 * Read-only verification report confirming recovery attempt chain integrity and ledger reconciliation parity.
 */
public record RepaymentRecoveryVerificationReport(
        UUID tenantId,
        UUID recoveryId,
        UUID loanId,
        RepaymentRecoveryStatus status,
        int totalAttempts,
        boolean attemptChainIntact,
        boolean ledgerReconciled,
        String brokenReason
) {
    public RepaymentRecoveryVerificationReport {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(recoveryId, "recoveryId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(brokenReason, "brokenReason must not be null");
    }
}
