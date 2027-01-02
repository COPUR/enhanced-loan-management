package com.loanmanagement.runtime.repayment.idempotency;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence port for tenant-scoped loan repayment reconciliation idempotency records,
 * append-only SHA-256 hash-chained events, and transactional outbox entries.
 */
public interface RepaymentIdempotencyStore {

    Optional<RepaymentIdempotencyRecord> findByKey(UUID tenantId, String idempotencyKey);

    Optional<RepaymentIdempotencyRecord> findById(UUID tenantId, UUID recordId);

    boolean existsRecordInAnyTenant(UUID recordId);

    boolean tryAcquireClaim(
            RepaymentIdempotencyRecord claimRecord,
            RepaymentIdempotencyEvent claimEvent,
            RepaymentIdempotencyOutboxEvent outboxEvent
    );

    RepaymentIdempotencyRecord commitTransitionAtomically(
            RepaymentIdempotencyRecord updatedRecord,
            long expectedVersion,
            RepaymentIdempotencyEvent event,
            RepaymentIdempotencyOutboxEvent outboxEvent
    );

    RepaymentIdempotencyRecord recordRejectedAuditEvent(
            RepaymentIdempotencyRecord updatedRecord,
            long expectedVersion,
            RepaymentIdempotencyEvent rejectionEvent
    );

    List<RepaymentIdempotencyEvent> findEvents(UUID tenantId, UUID recordId);

    List<RepaymentIdempotencyOutboxEvent> findOutboxEvents(UUID tenantId);
}
