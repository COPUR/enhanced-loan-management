package com.loanmanagement.runtime.ddh.symbol;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * BIAN Control Record for an issued Digital Dirham wallet statement (ELMS-71).
 */
public record DdhStatementRecord(
        UUID tenantId,
        UUID statementId,
        UUID holderId,
        UUID walletId,
        String statementPeriod,
        String currency,
        DirhamForm dirhamForm,
        ClientSymbolSupport clientCapability,
        BigDecimal openingBalance,
        BigDecimal closingBalance,
        DirhamRenderedAmount openingBalanceDisplay,
        DirhamRenderedAmount closingBalanceDisplay,
        List<DdhStatementLineView> lines,
        DdhStatementControlStatus status,
        long version,
        Instant issuedAt,
        Instant updatedAt
) {
    public DdhStatementRecord {
        lines = lines == null ? List.of() : List.copyOf(lines);
    }
}
