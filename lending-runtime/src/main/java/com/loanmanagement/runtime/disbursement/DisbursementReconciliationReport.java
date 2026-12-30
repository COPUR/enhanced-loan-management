package com.loanmanagement.runtime.disbursement;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Reconciliation result proving debits equal credits and match approved principal.
 */
public record DisbursementReconciliationReport(
        UUID tenantId,
        UUID loanId,
        BigDecimal totalDebits,
        BigDecimal totalCredits,
        BigDecimal netDrift,
        BigDecimal expectedPrincipal,
        boolean balanced,
        String diagnosticMessage) {

    public DisbursementReconciliationReport {
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(loanId, "loanId is required");
        Objects.requireNonNull(totalDebits, "totalDebits is required");
        Objects.requireNonNull(totalCredits, "totalCredits is required");
        Objects.requireNonNull(netDrift, "netDrift is required");
        Objects.requireNonNull(expectedPrincipal, "expectedPrincipal is required");
        Objects.requireNonNull(diagnosticMessage, "diagnosticMessage is required");
    }
}
