package com.loanmanagement.runtime.origination.choreography;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence port for tenant-scoped loan origination choreography state, append-only transitions,
 * and transactional outbox events.
 */
public interface LoanChoreographyStore {

    Optional<LoanChoreographyRecord> findById(UUID tenantId, UUID choreographyId);

    Optional<LoanChoreographyRecord> findByOriginationIdempotencyKey(UUID tenantId, String idempotencyKey);

    Optional<LoanChoreographyReceipt> findCommandReceipt(UUID tenantId, String commandScope, String idempotencyKey);

    Optional<String> findCommandFingerprint(UUID tenantId, String commandScope, String idempotencyKey);

    void saveOrigination(
            LoanChoreographyRecord record,
            LoanChoreographyTransitionEntry entry,
            LoanChoreographyOutboxEvent outboxEvent,
            String commandScope,
            String idempotencyKey,
            String payloadFingerprint,
            LoanChoreographyReceipt receipt
    );

    void saveTransition(
            LoanChoreographyRecord updatedRecord,
            long expectedVersion,
            LoanChoreographyTransitionEntry entry,
            LoanChoreographyOutboxEvent outboxEvent,
            String commandScope,
            String idempotencyKey,
            String payloadFingerprint,
            LoanChoreographyReceipt receipt
    );

    List<LoanChoreographyTransitionEntry> findTransitions(UUID tenantId, UUID choreographyId);

    List<LoanChoreographyOutboxEvent> findOutboxEvents(UUID tenantId);
}
