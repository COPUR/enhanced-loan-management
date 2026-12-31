package com.loanmanagement.runtime.ddh.multiwallet;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Snapshot of a holder's collective Digital Dirham wallet holdings and remaining headroom.
 */
public record DdhCollectiveHolderSummary(
        UUID tenantId,
        UUID holderId,
        DdhHolderType holderType,
        int activeWalletCount,
        int maxAllowedWallets,
        BigDecimal collectiveBalance,
        BigDecimal collectiveHoldingLimit,
        BigDecimal remainingHeadroom,
        String currency
) {
}
