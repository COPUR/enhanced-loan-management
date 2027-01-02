package com.loanmanagement.runtime.disbursement.concurrencyguard;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Tenant-isolated persistence port for fencing-token disbursement leases,
 * append-only concurrency contention journal entries, and transactional outbox events.
 */
public interface DisbursementConcurrencyControlStore {

    record LeaseAcquisition(DisbursementLeaseRecord lease, boolean takenOver) {
        public LeaseAcquisition {
            Objects.requireNonNull(lease, "lease must not be null");
        }
    }

    Optional<DisbursementLeaseRecord> findLease(UUID tenantId, UUID loanId);

    LeaseAcquisition acquireOrSupersedeLease(
            UUID tenantId,
            UUID loanId,
            String ownerCorrelationId,
            Instant now,
            Instant expiresAt
    );

    void releaseLease(UUID tenantId, UUID loanId, long fencingToken, Instant now);

    long currentHighestFencingToken(UUID tenantId, UUID loanId);

    void appendJournalEntry(DisbursementConcurrencyJournalEntry entry);

    List<DisbursementConcurrencyJournalEntry> findJournalEntries(UUID tenantId, UUID loanId);

    void appendOutboxEvent(DisbursementConcurrencyOutboxEvent event);

    List<DisbursementConcurrencyOutboxEvent> findOutboxEvents(UUID tenantId);
}
