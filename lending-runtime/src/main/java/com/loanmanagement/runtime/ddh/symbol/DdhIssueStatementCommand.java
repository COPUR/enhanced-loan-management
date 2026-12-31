package com.loanmanagement.runtime.ddh.symbol;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * Command to issue an auditable Digital Dirham wallet statement with official symbol support.
 */
public record DdhIssueStatementCommand(
        UUID tenantId,
        UUID holderId,
        UUID walletId,
        String statementPeriod,
        String currency,
        BigDecimal openingBalance,
        BigDecimal closingBalance,
        List<DdhStatementLineInput> lines,
        String dirhamForm,
        String clientCapability,
        String idempotencyKey,
        String actorRole,
        String correlationId
) {
}
