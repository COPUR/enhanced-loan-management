package com.loanmanagement.runtime.disbursement.audit;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Result of verifying hash-chain tamper-evidence and principal reconciliation across a loan's audit trail.
 */
public record AuditChainVerificationReport(
        UUID tenantId,
        UUID loanId,
        int totalEntries,
        boolean chainIntact,
        boolean reconciled,
        BigDecimal expectedPrincipal,
        BigDecimal auditedDisbursedPrincipal,
        BigDecimal variance,
        String brokenReason
) {
    public AuditChainVerificationReport {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(expectedPrincipal, "expectedPrincipal must not be null");
        Objects.requireNonNull(auditedDisbursedPrincipal, "auditedDisbursedPrincipal must not be null");
        Objects.requireNonNull(variance, "variance must not be null");
        Objects.requireNonNull(brokenReason, "brokenReason must not be null");
    }
}
