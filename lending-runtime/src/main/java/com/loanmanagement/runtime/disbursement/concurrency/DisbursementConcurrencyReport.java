package com.loanmanagement.runtime.disbursement.concurrency;

import com.loanmanagement.runtime.disbursement.audit.AuditChainVerificationReport;

import java.util.Objects;
import java.util.UUID;

/**
 * Combined concurrency safety and hash-chained ledger reconciliation report for a loan.
 */
public record DisbursementConcurrencyReport(
        UUID tenantId,
        UUID loanId,
        long highestFencingToken,
        int primaryExecutions,
        int idempotentReplays,
        int rejectedConflicts,
        AuditChainVerificationReport ledgerReconciliation,
        boolean concurrencySafe
) {

    public DisbursementConcurrencyReport {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(ledgerReconciliation, "ledgerReconciliation must not be null");
    }
}
