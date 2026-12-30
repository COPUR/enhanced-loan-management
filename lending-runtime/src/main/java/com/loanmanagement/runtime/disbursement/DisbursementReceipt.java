package com.loanmanagement.runtime.disbursement;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Auditable receipt returned for an executed or idempotently replayed loan disbursement.
 */
public record DisbursementReceipt(
        UUID disbursementId,
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        BigDecimal principalAmount,
        String currency,
        long newVersion,
        boolean replayed,
        List<LedgerJournalEntry> journalEntries,
        DisbursementOutboxEvent outboxEvent
) {
    public DisbursementReceipt {
        Objects.requireNonNull(disbursementId, "disbursementId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(principalAmount, "principalAmount must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        journalEntries = List.copyOf(Objects.requireNonNull(journalEntries, "journalEntries must not be null"));
        Objects.requireNonNull(outboxEvent, "outboxEvent must not be null");
    }

    public DisbursementReceipt asReplayed() {
        return new DisbursementReceipt(
                disbursementId,
                tenantId,
                loanId,
                idempotencyKey,
                principalAmount,
                currency,
                newVersion,
                true,
                journalEntries,
                outboxEvent
        );
    }
}
