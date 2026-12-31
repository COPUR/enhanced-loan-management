package com.loanmanagement.runtime.ddh.multiwallet;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * BIAN Control Record for an individual Digital Dirham wallet belonging to a holder.
 */
public record DdhWalletRecord(
        UUID tenantId,
        UUID walletId,
        UUID holderId,
        DdhHolderType holderType,
        String intermediaryCode,
        String walletLabel,
        String currency,
        BigDecimal balance,
        DdhWalletControlStatus status,
        long version,
        Instant createdAt,
        Instant updatedAt
) {
    public DdhWalletRecord {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(walletId, "walletId must not be null");
        Objects.requireNonNull(holderId, "holderId must not be null");
        Objects.requireNonNull(holderType, "holderType must not be null");
        Objects.requireNonNull(intermediaryCode, "intermediaryCode must not be null");
        Objects.requireNonNull(walletLabel, "walletLabel must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(balance, "balance must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
