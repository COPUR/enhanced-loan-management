package com.loanmanagement.runtime.repayment.concurrency;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence port for tenant-scoped loan repayment concurrency leases, append-only contention events,
 * and transactional concurrency outbox records.
 */
public interface RepaymentConcurrencyStore {

    Optional<RepaymentConcurrencyLease> findLease(UUID tenantId, UUID loanId);

    RepaymentConcurrencyLease saveLease(RepaymentConcurrencyLease lease);

    void appendEvent(RepaymentConcurrencyEvent event);

    List<RepaymentConcurrencyEvent> findEvents(UUID tenantId, UUID loanId);

    void appendOutboxEvent(RepaymentConcurrencyOutboxEvent outboxEvent);

    List<RepaymentConcurrencyOutboxEvent> findOutboxEvents(UUID tenantId);
}
