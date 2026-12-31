package com.loanmanagement.runtime.ddh.multiwallet;

/**
 * Outcome receipt returned from Digital Dirham multi-wallet commands.
 */
public record DdhWalletReceipt(
        DdhWalletRecord wallet,
        DdhCollectiveHolderSummary collectiveSummary,
        DdhWalletAuditEntry auditEntry,
        DdhMultiWalletOutboxEvent outboxEvent,
        boolean replayed
) {
    public DdhWalletReceipt asReplayed() {
        return new DdhWalletReceipt(wallet, collectiveSummary, auditEntry, outboxEvent, true);
    }
}
