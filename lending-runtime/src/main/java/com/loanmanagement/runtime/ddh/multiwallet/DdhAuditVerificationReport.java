package com.loanmanagement.runtime.ddh.multiwallet;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Verification report proving hash-chain integrity and collective balance conservation across a holder's DDH wallets.
 */
public record DdhAuditVerificationReport(
        UUID tenantId,
        UUID holderId,
        int auditEntryCount,
        int activeWalletCount,
        boolean chainIntact,
        boolean reconciled,
        BigDecimal activeCollectiveBalance,
        BigDecimal auditedNetBalance,
        BigDecimal variance,
        String terminalHash
) {
}
