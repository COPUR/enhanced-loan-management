package com.loanmanagement.runtime.repayment.concurrency;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence port for tenant-scoped loan repayment concurrency records, append-only events, and outbox.
 */
public interface RepaymentConcurrencyStore {

    Optional<RepaymentConcurrencyRecord> findRecordByIdempotencyKey(UUID tenantId, String idempotencyKey);

    List<RepaymentConcurrencyEvent> findEvents(UUID tenantId, UUID loanId);

    List<RepaymentConcurrencyOutboxEvent> findOutboxEvents(UUID tenantId);

    void commitConcurrencyTransitionAtomically(
            RepaymentConcurrencyRecord recordOrNull,
            RepaymentConcurrencyEvent event,
            RepaymentConcurrencyOutboxEvent outboxEventOrNull
    );
}
