package com.loanmanagement.runtime.origination.choreography;

import java.util.UUID;

/**
 * Command to advance or compensate a Loan Origination Choreography Control Record.
 */
public record ChoreographyTransitionCommand(
        UUID tenantId,
        UUID choreographyId,
        String idempotencyKey,
        long expectedVersion,
        String externalReference,
        String actorRole,
        String correlationId
) {
}
