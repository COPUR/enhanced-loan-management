package com.loanmanagement.runtime.origination.choreography;

import java.time.Instant;
import java.util.UUID;

/**
 * Append-only SHA-256 hash-chained choreography state transition audit entry.
 */
public record LoanChoreographyTransitionEntry(
        UUID tenantId,
        UUID entryId,
        UUID choreographyId,
        long sequenceNumber,
        LoanChoreographyAction action,
        LoanChoreographyStatus fromStatus,
        LoanChoreographyStatus toStatus,
        String idempotencyKey,
        String actorRole,
        String correlationId,
        String detail,
        String previousHash,
        String entryHash,
        Instant recordedAt
) {
    public static final String GENESIS_HASH = "GENESIS";
}
