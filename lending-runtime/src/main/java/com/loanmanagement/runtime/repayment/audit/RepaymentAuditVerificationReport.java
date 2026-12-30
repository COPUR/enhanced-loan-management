package com.loanmanagement.runtime.repayment.audit;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Result of verifying the tamper-evident audit hash chain and reconciling schedule and ledger balances.
 */
public record RepaymentAuditVerificationReport(
        UUID tenantId,
        UUID loanId,
        int totalEntries,
        boolean chainIntact,
        boolean scheduleBalanced,
        boolean reconciled,
        BigDecimal originalPrincipal,
        BigDecimal remainingPrincipal,
        BigDecimal auditedPrincipalPaid,
        BigDecimal auditedInterestPaid,
        BigDecimal principalVariance,
        BigDecimal interestVariance,
        String brokenReason
) {
    public RepaymentAuditVerificationReport {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(originalPrincipal, "originalPrincipal must not be null");
        Objects.requireNonNull(remainingPrincipal, "remainingPrincipal must not be null");
        Objects.requireNonNull(auditedPrincipalPaid, "auditedPrincipalPaid must not be null");
        Objects.requireNonNull(auditedInterestPaid, "auditedInterestPaid must not be null");
        Objects.requireNonNull(principalVariance, "principalVariance must not be null");
        Objects.requireNonNull(interestVariance, "interestVariance must not be null");
        Objects.requireNonNull(brokenReason, "brokenReason must not be null");
    }
}
