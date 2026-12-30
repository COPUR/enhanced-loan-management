package com.loanmanagement.runtime.disbursement;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Auditable receipt produced upon single-execution loan disbursement and ledger reconciliation.
 */
public record DisbursementReceipt(
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        BigDecimal disbursedAmount,
        String currency,
        String borrowerAccountRef,
        LoanDisbursementStatus statusAfter,
        long versionAfter,
        boolean idempotentReplay,
        UUID outboxEventId,
        List<DoubleEntryLedgerPosting> ledgerPostings,
        DisbursementReconciliationReport reconciliationReport) {

    public DisbursementReceipt {
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(loanId, "loanId is required");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey is required");
        Objects.requireNonNull(disbursedAmount, "disbursedAmount is required");
        Objects.requireNonNull(currency, "currency is required");
        Objects.requireNonNull(borrowerAccountRef, "borrowerAccountRef is required");
        Objects.requireNonNull(statusAfter, "statusAfter is required");
        Objects.requireNonNull(outboxEventId, "outboxEventId is required");
        Objects.requireNonNull(ledgerPostings, "ledgerPostings is required");
        ledgerPostings = List.copyOf(ledgerPostings);
        Objects.requireNonNull(reconciliationReport, "reconciliationReport is required");
    }

    public DisbursementReceipt asReplay() {
        return new DisbursementReceipt(
                tenantId,
                loanId,
                idempotencyKey,
                disbursedAmount,
                currency,
                borrowerAccountRef,
                statusAfter,
                versionAfter,
                true,
                outboxEventId,
                ledgerPostings,
                reconciliationReport);
    }
}
