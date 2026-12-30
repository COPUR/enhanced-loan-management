package com.loanmanagement.runtime.disbursement;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Single leg of a balanced double-entry loan disbursement ledger journal.
 */
public record DoubleEntryLedgerPosting(
        UUID postingId,
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        String accountRef,
        LedgerEntrySide side,
        BigDecimal amount,
        String currency,
        Instant postedAt) {

    public DoubleEntryLedgerPosting {
        Objects.requireNonNull(postingId, "postingId is required");
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(loanId, "loanId is required");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey is required");
        Objects.requireNonNull(accountRef, "accountRef is required");
        Objects.requireNonNull(side, "side is required");
        Objects.requireNonNull(amount, "amount is required");
        if (amount.signum() <= 0) {
            throw new IllegalArgumentException("amount must be strictly positive");
        }
        Objects.requireNonNull(currency, "currency is required");
        Objects.requireNonNull(postedAt, "postedAt is required");
        amount = amount.setScale(2, RoundingMode.HALF_EVEN);
    }
}
