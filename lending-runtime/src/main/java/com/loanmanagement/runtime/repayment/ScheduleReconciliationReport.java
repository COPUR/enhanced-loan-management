package com.loanmanagement.runtime.repayment;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Result of reconciling loan repayment schedule principal-interest balance invariants.
 */
public record ScheduleReconciliationReport(
        UUID tenantId,
        UUID loanId,
        BigDecimal originalPrincipal,
        BigDecimal scheduledPrincipalTotal,
        BigDecimal totalPrincipalPaid,
        BigDecimal remainingPrincipal,
        BigDecimal principalDrift,
        boolean reconciled,
        boolean negativeBalanceDetected
) {
    public ScheduleReconciliationReport {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(originalPrincipal, "originalPrincipal must not be null");
        Objects.requireNonNull(scheduledPrincipalTotal, "scheduledPrincipalTotal must not be null");
        Objects.requireNonNull(totalPrincipalPaid, "totalPrincipalPaid must not be null");
        Objects.requireNonNull(remainingPrincipal, "remainingPrincipal must not be null");
        Objects.requireNonNull(principalDrift, "principalDrift must not be null");
    }
}
