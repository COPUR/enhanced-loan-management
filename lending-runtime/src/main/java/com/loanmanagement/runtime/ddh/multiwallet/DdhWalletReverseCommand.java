package com.loanmanagement.runtime.ddh.multiwallet;

import java.util.UUID;

/**
 * Command to reverse/redeem and close a Digital Dirham wallet, restoring collective holding headroom.
 */
public record DdhWalletReverseCommand(
        UUID tenantId,
        UUID holderId,
        UUID walletId,
        long expectedVersion,
        String reasonCode,
        String idempotencyKey,
        String actorRole,
        String correlationId
) {
}
