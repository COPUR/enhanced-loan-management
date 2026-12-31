package com.loanmanagement.runtime.ddh.symbol;

import java.util.UUID;

/**
 * Command to void (BIAN CONTROL_VOID -> REVERSED) a settled Digital Dirham statement with optimistic locking.
 */
public record DdhVoidStatementCommand(
        UUID tenantId,
        UUID holderId,
        UUID statementId,
        long expectedVersion,
        String reasonCode,
        String idempotencyKey,
        String actorRole,
        String correlationId
) {
}
