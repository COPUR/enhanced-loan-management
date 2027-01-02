package com.loanmanagement.runtime.disbursement.concurrencyguard;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe in-memory implementation of {@link DisbursementConcurrencyControlStore}
 * honoring tenant isolation, monotonic fencing tokens, expired lease takeover,
 * and append-only journal/outbox semantics.
 */
public class InMemoryDisbursementConcurrencyControlStore implements DisbursementConcurrencyControlStore {

    private final Map<String, Object> keyMonitors = new ConcurrentHashMap<>();
    private final Map<String, DisbursementLeaseRecord> leases = new ConcurrentHashMap<>();
    private final Map<String, List<DisbursementConcurrencyJournalEntry>> journals = new ConcurrentHashMap<>();
    private final Map<UUID, List<DisbursementConcurrencyOutboxEvent>> outboxByTenant = new ConcurrentHashMap<>();

    public void seedActiveLease(DisbursementLeaseRecord lease) {
        Objects.requireNonNull(lease, "lease must not be null");
        String key = compositeKey(lease.tenantId(), lease.loanId());
        synchronized (monitorFor(key)) {
            leases.put(key, lease);
        }
    }

    @Override
    public Optional<DisbursementLeaseRecord> findLease(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        String key = compositeKey(tenantId, loanId);
        synchronized (monitorFor(key)) {
            return Optional.ofNullable(leases.get(key));
        }
    }

    @Override
    public LeaseAcquisition acquireOrSupersedeLease(
            UUID tenantId,
            UUID loanId,
            String ownerCorrelationId,
            Instant now,
            Instant expiresAt
    ) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(ownerCorrelationId, "ownerCorrelationId must not be null");
        Objects.requireNonNull(now, "now must not be null");
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");

        String key = compositeKey(tenantId, loanId);
        synchronized (monitorFor(key)) {
            DisbursementLeaseRecord existing = leases.get(key);
            boolean takenOver = false;
            long nextToken;
            long nextVersion;

            if (existing == null) {
                nextToken = 1L;
                nextVersion = 0L;
            } else if (existing.state() == DisbursementLeaseState.ACTIVE && !existing.isExpiredAt(now)) {
                throw new DisbursementConcurrencyControlException(
                        DisbursementConcurrencyViolationReason.LEASE_ACQUISITION_TIMEOUT,
                        tenantId,
                        loanId,
                        ownerCorrelationId,
                        existing.version(),
                        existing.fencingToken(),
                        "Active unexpired lease already held for loan " + loanId
                                + " (fencingToken=" + existing.fencingToken() + ")"
                );
            } else {
                takenOver = existing.state() == DisbursementLeaseState.ACTIVE && existing.isExpiredAt(now);
                nextToken = existing.fencingToken() + 1L;
                nextVersion = existing.version() + 1L;
            }

            DisbursementLeaseRecord acquired = new DisbursementLeaseRecord(
                    UUID.randomUUID(),
                    tenantId,
                    loanId,
                    nextToken,
                    ownerCorrelationId,
                    now,
                    expiresAt,
                    DisbursementLeaseState.ACTIVE,
                    nextVersion
            );
            leases.put(key, acquired);
            return new LeaseAcquisition(acquired, takenOver);
        }
    }

    @Override
    public void releaseLease(UUID tenantId, UUID loanId, long fencingToken, Instant now) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(now, "now must not be null");

        String key = compositeKey(tenantId, loanId);
        synchronized (monitorFor(key)) {
            DisbursementLeaseRecord existing = leases.get(key);
            if (existing != null
                    && existing.fencingToken() == fencingToken
                    && existing.state() == DisbursementLeaseState.ACTIVE) {
                leases.put(key, new DisbursementLeaseRecord(
                        existing.leaseId(),
                        existing.tenantId(),
                        existing.loanId(),
                        existing.fencingToken(),
                        existing.ownerCorrelationId(),
                        existing.acquiredAt(),
                        existing.expiresAt(),
                        DisbursementLeaseState.RELEASED,
                        existing.version() + 1L
                ));
            }
        }
    }

    @Override
    public long currentHighestFencingToken(UUID tenantId, UUID loanId) {
        return findLease(tenantId, loanId).map(DisbursementLeaseRecord::fencingToken).orElse(0L);
    }

    @Override
    public void appendJournalEntry(DisbursementConcurrencyJournalEntry entry) {
        Objects.requireNonNull(entry, "entry must not be null");
        String key = compositeKey(entry.tenantId(), entry.loanId());
        List<DisbursementConcurrencyJournalEntry> list = journals.computeIfAbsent(key, ignored -> new ArrayList<>());
        synchronized (list) {
            list.add(entry);
        }
    }

    @Override
    public List<DisbursementConcurrencyJournalEntry> findJournalEntries(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        List<DisbursementConcurrencyJournalEntry> list = journals.get(compositeKey(tenantId, loanId));
        if (list == null) {
            return List.of();
        }
        synchronized (list) {
            return Collections.unmodifiableList(new ArrayList<>(list));
        }
    }

    @Override
    public void appendOutboxEvent(DisbursementConcurrencyOutboxEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        List<DisbursementConcurrencyOutboxEvent> list =
                outboxByTenant.computeIfAbsent(event.tenantId(), ignored -> new ArrayList<>());
        synchronized (list) {
            list.add(event);
        }
    }

    @Override
    public List<DisbursementConcurrencyOutboxEvent> findOutboxEvents(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        List<DisbursementConcurrencyOutboxEvent> list = outboxByTenant.get(tenantId);
        if (list == null) {
            return List.of();
        }
        synchronized (list) {
            return Collections.unmodifiableList(new ArrayList<>(list));
        }
    }

    private Object monitorFor(String key) {
        return keyMonitors.computeIfAbsent(key, ignored -> new Object());
    }

    private static String compositeKey(UUID tenantId, UUID loanId) {
        return tenantId + ":" + loanId;
    }
}
