package com.loanmanagement.runtime.disbursement.concurrencyguard;

import com.loanmanagement.runtime.disbursement.audit.AuditChainVerificationReport;

import java.util.Objects;
import java.util.UUID;

/**
 * Read-only forensic reconciliation and concurrency invariant report for a tenant loan.
 */
public record DisbursementConcurrencyVerificationReport(
        UUID tenantId,
        UUID loanId,
        long highestFencingToken,
        int primaryExecutions,
        int idempotentReplays,
        int rejectedConflicts,
        int leaseTakeovers,
        boolean activeLeaseHeld,
        AuditChainVerificationReport ledgerReconciliation,
        boolean concurrencySafe
) {
    public DisbursementConcurrencyVerificationReport {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(ledgerReconciliation, "ledgerReconciliation must not be null");
    }
}
