package com.loanmanagement.runtime.disbursement;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Result of reconciling double-entry disbursement journal postings against disbursed principal.
 */
public record LedgerReconciliationReport(
        UUID tenantId,
        UUID loanId,
        BigDecimal disbursedPrincipal,
        BigDecimal totalDebits,
        BigDecimal totalCredits,
        BigDecimal variance,
        int entryCount,
        boolean balanced,
        boolean reconciled
) {
    public LedgerReconciliationReport {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(disbursedPrincipal, "disbursedPrincipal must not be null");
        Objects.requireNonNull(totalDebits, "totalDebits must not be null");
        Objects.requireNonNull(totalCredits, "totalCredits must not be null");
        Objects.requireNonNull(variance, "variance must not be null");
    }
}
