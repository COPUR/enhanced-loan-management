package com.loanmanagement.runtime.ddh.symbol;

/**
 * Atomic receipt returned from ELMS-71 statement issuance and void commands.
 */
public record DdhStatementReceipt(
        DdhStatementRecord statement,
        DdhSymbolAuditEntry auditEntry,
        DdhSymbolOutboxEvent outboxEvent,
        boolean replayed
) {
    public DdhStatementReceipt asReplayed() {
        return new DdhStatementReceipt(statement, auditEntry, outboxEvent, true);
    }
}
