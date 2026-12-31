package com.loanmanagement.runtime.ddh.symbol;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Tamper-evident SHA-256 hash-chained audit entry for ELMS-71 statement transitions.
 */
public record DdhSymbolAuditEntry(
        UUID tenantId,
        UUID entryId,
        UUID holderId,
        UUID statementId,
        long sequenceNumber,
        DdhStatementAction action,
        DdhStatementControlStatus fromStatus,
        DdhStatementControlStatus toStatus,
        BigDecimal closingBalance,
        String currency,
        String dirhamForm,
        String clientCapability,
        String actorRole,
        String correlationId,
        String previousHash,
        String entryHash,
        Instant recordedAt
) {
    public static final String GENESIS_HASH = "0".repeat(64);
}
