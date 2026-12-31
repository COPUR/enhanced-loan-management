package com.loanmanagement.runtime.ddh.multiwallet;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Read-only decision result when evaluating whether an incoming amount fits within a holder's collective DDH cap.
 */
public record DdhCollectiveLimitCheckResult(
        UUID tenantId,
        UUID holderId,
        DdhHolderType holderType,
        int activeWalletCount,
        BigDecimal collectiveBalance,
        BigDecimal requestedAmount,
        BigDecimal projectedBalance,
        BigDecimal collectiveLimit,
        BigDecimal remainingHeadroom,
        BigDecimal excessAmount,
        boolean withinCollectiveLimit
) {
}
