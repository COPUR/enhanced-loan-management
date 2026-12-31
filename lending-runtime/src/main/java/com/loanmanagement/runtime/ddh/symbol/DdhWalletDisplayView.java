package com.loanmanagement.runtime.ddh.symbol;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Rendered wallet display view retaining ISO 4217 AED in API fields while providing official Dirham presentation.
 */
public record DdhWalletDisplayView(
        UUID tenantId,
        UUID holderId,
        UUID walletId,
        String walletLabel,
        BigDecimal balance,
        String currency,
        DirhamRenderedAmount balanceDisplay,
        BigDecimal collectiveBalance,
        DirhamRenderedAmount collectiveBalanceDisplay,
        BigDecimal collectiveLimit,
        DirhamRenderedAmount collectiveLimitDisplay,
        Instant evaluatedAt
) {
}
