package com.loanmanagement.runtime.disbursement;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable double-entry ledger journal line posted during loan disbursement.
 */
public record LedgerJournalEntry(
        UUID entryId,
        UUID tenantId,
        UUID loanId,
        LedgerEntrySide side,
        String accountCode,
        BigDecimal amount,
        String currency,
        Instant postedAt
) {
    public LedgerJournalEntry {
        Objects.requireNonNull(entryId, "entryId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(side, "side must not be null");
        Objects.requireNonNull(accountCode, "accountCode must not be null");
        Objects.requireNonNull(amount, "amount must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(postedAt, "postedAt must not be null");
    }
}
