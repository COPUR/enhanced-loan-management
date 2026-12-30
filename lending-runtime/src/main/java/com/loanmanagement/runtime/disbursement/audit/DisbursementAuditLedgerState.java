package com.loanmanagement.runtime.disbursement.audit;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant-scoped loan disbursement aggregate state with optimistic locking version
 * and head pointer to the hash-chained audit trail.
 */
public record DisbursementAuditLedgerState(
        UUID tenantId,
        UUID loanId,
        BigDecimal approvedPrincipal,
        String currency,
        boolean disbursed,
        long version,
        long lastAuditSequence,
        String lastAuditHash
) {
    public DisbursementAuditLedgerState {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(approvedPrincipal, "approvedPrincipal must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(lastAuditHash, "lastAuditHash must not be null");
    }
}
