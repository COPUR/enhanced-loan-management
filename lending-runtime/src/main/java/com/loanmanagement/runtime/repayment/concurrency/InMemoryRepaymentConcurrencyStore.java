package com.loanmanagement.runtime.repayment.concurrency;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe, tenant-isolated in-memory implementation of {@link RepaymentConcurrencyStore}.
 */
public class InMemoryRepaymentConcurrencyStore implements RepaymentConcurrencyStore {

    private final Map<String, RepaymentConcurrencyLease> leasesByLoan = new ConcurrentHashMap<>();
    private final Map<String, List<RepaymentConcurrencyEvent>> eventsByLoan = new ConcurrentHashMap<>();
    private final Map<UUID, List<RepaymentConcurrencyOutboxEvent>> outboxByTenant = new ConcurrentHashMap<>();

    @Override
    public Optional<RepaymentConcurrencyLease> findLease(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        return Optional.ofNullable(leasesByLoan.get(compositeKey(tenantId, loanId)));
    }

    @Override
    public RepaymentConcurrencyLease saveLease(RepaymentConcurrencyLease lease) {
        Objects.requireNonNull(lease, "lease must not be null");
        leasesByLoan.put(compositeKey(lease.tenantId(), lease.loanId()), lease);
        return lease;
    }

    @Override
    public void appendEvent(RepaymentConcurrencyEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        List<RepaymentConcurrencyEvent> list = eventsByLoan.computeIfAbsent(
                compositeKey(event.tenantId(), event.loanId()),
                ignored -> new ArrayList<>()
        );
        synchronized (list) {
            list.add(event);
        }
    }

    @Override
    public List<RepaymentConcurrencyEvent> findEvents(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        List<RepaymentConcurrencyEvent> list = eventsByLoan.get(compositeKey(tenantId, loanId));
        if (list == null) {
            return List.of();
        }
        synchronized (list) {
            return Collections.unmodifiableList(new ArrayList<>(list));
        }
    }

    @Override
    public void appendOutboxEvent(RepaymentConcurrencyOutboxEvent outboxEvent) {
        Objects.requireNonNull(outboxEvent, "outboxEvent must not be null");
        List<RepaymentConcurrencyOutboxEvent> list = outboxByTenant.computeIfAbsent(
                outboxEvent.tenantId(),
                ignored -> new ArrayList<>()
        );
        synchronized (list) {
            list.add(outboxEvent);
        }
    }

    @Override
    public List<RepaymentConcurrencyOutboxEvent> findOutboxEvents(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        List<RepaymentConcurrencyOutboxEvent> list = outboxByTenant.get(tenantId);
        if (list == null) {
            return List.of();
        }
        synchronized (list) {
            return Collections.unmodifiableList(new ArrayList<>(list));
        }
    }

    private static String compositeKey(UUID tenantId, UUID loanId) {
        return tenantId + ":" + loanId;
    }
}
