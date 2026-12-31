package com.loanmanagement.runtime.ddh.multiwallet;

import java.util.UUID;

/**
 * Command to open a Digital Dirham wallet for an eligible holder under an LFI/SVF intermediary.
 */
public record DdhWalletOpenCommand(
        UUID tenantId,
        UUID holderId,
        String holderType,
        boolean kycVerified,
        String intermediaryCode,
        String walletLabel,
        String currency,
        String idempotencyKey,
        String actorRole,
        String correlationId
) {
}
