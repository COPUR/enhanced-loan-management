package com.loanmanagement.runtime.ddh.multiwallet;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Tamper-evident, SHA-256 hash-chained append-only audit entry for Digital Dirham holder wallet transitions.
 */
public record DdhWalletAuditEntry(
        UUID tenantId,
        UUID entryId,
        UUID holderId,
        UUID walletId,
        long sequenceNumber,
        DdhWalletAction action,
        DdhWalletControlStatus fromStatus,
        DdhWalletControlStatus toStatus,
        BigDecimal deltaAmount,
        BigDecimal collectiveBalanceAfter,
        String actorRole,
        String correlationId,
        String previousHash,
        String entryHash,
        Instant recordedAt
) {
    public static final String GENESIS_HASH = "0".repeat(64);
}
