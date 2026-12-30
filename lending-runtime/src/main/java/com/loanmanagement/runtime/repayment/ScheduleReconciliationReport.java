package com.loanmanagement.runtime.repayment;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Result of checking conservation and alignment between ledger principal and repayment schedule.
 */
public record ScheduleReconciliationReport(
        UUID tenantId,
        UUID loanId,
        BigDecimal ledgerRemainingPrincipal,
        BigDecimal scheduleRemainingPrincipal,
        BigDecimal ledgerPaidPrincipal,
        BigDecimal originalPrincipal,
        BigDecimal driftAmount,
        boolean balanced,
        String diagnosticMessage) {

    public ScheduleReconciliationReport {
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(loanId, "loanId is required");
        Objects.requireNonNull(ledgerRemainingPrincipal, "ledgerRemainingPrincipal is required");
        Objects.requireNonNull(scheduleRemainingPrincipal, "scheduleRemainingPrincipal is required");
        Objects.requireNonNull(ledgerPaidPrincipal, "ledgerPaidPrincipal is required");
        Objects.requireNonNull(originalPrincipal, "originalPrincipal is required");
        Objects.requireNonNull(driftAmount, "driftAmount is required");
        Objects.requireNonNull(diagnosticMessage, "diagnosticMessage is required");
    }
}
