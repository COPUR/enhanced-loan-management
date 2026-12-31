package com.loanmanagement.runtime.ddh.multiwallet;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Command to credit Digital Dirham funds to one of a holder's wallets subject to collective holding limit checks.
 */
public record DdhWalletCreditCommand(
        UUID tenantId,
        UUID holderId,
        UUID walletId,
        BigDecimal amount,
        String currency,
        long expectedVersion,
        String idempotencyKey,
        String actorRole,
        String correlationId
) {
}
