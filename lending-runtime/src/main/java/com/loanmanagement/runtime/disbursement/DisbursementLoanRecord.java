package com.loanmanagement.runtime.disbursement;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant-scoped loan disbursement aggregate state protected by optimistic locking version.
 */
public record DisbursementLoanRecord(
        UUID tenantId,
        UUID loanId,
        DisbursementStatus status,
        BigDecimal approvedPrincipal,
        String currency,
        long version
) {
    public DisbursementLoanRecord {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(approvedPrincipal, "approvedPrincipal must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
    }
}
