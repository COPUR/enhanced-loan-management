package com.loanmanagement.runtime.ddh.symbol;

import java.util.UUID;

/**
 * Verification report for a holder's SHA-256 hash-chained statement audit trail.
 */
public record DdhSymbolAuditVerificationReport(
        UUID tenantId,
        UUID holderId,
        int auditEntryCount,
        int activeStatementCount,
        boolean chainIntact,
        boolean isoAedPreserved,
        String headHash
) {
}
