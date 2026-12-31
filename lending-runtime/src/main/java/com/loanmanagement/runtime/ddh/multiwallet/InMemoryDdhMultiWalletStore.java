package com.loanmanagement.runtime.ddh.multiwallet;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Thread-safe, tenant-isolated, bounded-query store implementation for Digital Dirham multi-wallet access
 * with per-request query-counter instrumentation for I/O budget enforcement.
 */
@Component
public class InMemoryDdhMultiWalletStore implements DdhMultiWalletStore {

    private final Map<String, DdhWalletRecord> wallets = new LinkedHashMap<>();
    private final Map<UUID, UUID> walletTenantIndex = new LinkedHashMap<>();
    private final Map<String, StoredDdhIdempotency> idempotency = new LinkedHashMap<>();
    private final Map<String, List<DdhWalletAuditEntry>> auditByHolder = new LinkedHashMap<>();
    private final Map<UUID, List<DdhMultiWalletOutboxEvent>> outboxByTenant = new LinkedHashMap<>();
    private final AtomicInteger queryCounter = new AtomicInteger();

    @Override
    public synchronized Optional<StoredDdhIdempotency> findIdempotency(UUID tenantId, String idempotencyKey) {
        queryCounter.incrementAndGet();
        return Optional.ofNullable(idempotency.get(scopedKey(tenantId, idempotencyKey)));
    }

    @Override
    public synchronized Optional<DdhWalletRecord> findWallet(UUID tenantId, UUID walletId) {
        queryCounter.incrementAndGet();
        return Optional.ofNullable(wallets.get(scopedWalletKey(tenantId, walletId)));
    }

    @Override
    public synchronized boolean existsWalletAnyTenant(UUID walletId) {
        return walletTenantIndex.containsKey(walletId);
    }

    @Override
    public synchronized List<DdhWalletRecord> findWalletsByHolder(UUID tenantId, UUID holderId, int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be >= 1");
        }
        queryCounter.incrementAndGet();
        return wallets.values().stream()
                .filter(w -> w.tenantId().equals(tenantId) && w.holderId().equals(holderId))
                .sorted(Comparator.comparing(DdhWalletRecord::createdAt).thenComparing(DdhWalletRecord::walletId))
                .limit(limit)
                .toList();
    }

    @Override
    public synchronized List<DdhWalletAuditEntry> findAuditEntries(UUID tenantId, UUID holderId) {
        queryCounter.incrementAndGet();
        List<DdhWalletAuditEntry> entries = auditByHolder.get(scopedHolderKey(tenantId, holderId));
        return entries == null ? List.of() : List.copyOf(entries);
    }

    @Override
    public synchronized List<DdhMultiWalletOutboxEvent> findOutboxEvents(UUID tenantId) {
        List<DdhMultiWalletOutboxEvent> events = outboxByTenant.get(tenantId);
        return events == null ? List.of() : List.copyOf(events);
    }

    @Override
    public synchronized void commitTransition(
            DdhWalletRecord walletRecord,
            DdhWalletAuditEntry auditEntry,
            DdhMultiWalletOutboxEvent outboxEvent,
            StoredDdhIdempotency idempotencyRecord
    ) {
        Objects.requireNonNull(walletRecord, "walletRecord must not be null");
        Objects.requireNonNull(auditEntry, "auditEntry must not be null");
        Objects.requireNonNull(outboxEvent, "outboxEvent must not be null");
        Objects.requireNonNull(idempotencyRecord, "idempotencyRecord must not be null");

        queryCounter.incrementAndGet();
        String idemKey = scopedKey(idempotencyRecord.tenantId(), idempotencyRecord.idempotencyKey());
        if (idempotency.containsKey(idemKey)) {
            throw new DdhIdempotencyConflictException(
                    "Concurrent duplicate idempotency key: " + idempotencyRecord.idempotencyKey());
        }

        wallets.put(scopedWalletKey(walletRecord.tenantId(), walletRecord.walletId()), walletRecord);
        walletTenantIndex.put(walletRecord.walletId(), walletRecord.tenantId());
        auditByHolder.computeIfAbsent(
                scopedHolderKey(auditEntry.tenantId(), auditEntry.holderId()),
                ignored -> new ArrayList<>()
        ).add(auditEntry);
        outboxByTenant.computeIfAbsent(outboxEvent.tenantId(), ignored -> new ArrayList<>()).add(outboxEvent);
        idempotency.put(idemKey, idempotencyRecord);
    }

    public int resetAndReadQueryCount() {
        return queryCounter.getAndSet(0);
    }

    public int currentQueryCount() {
        return queryCounter.get();
    }

    private static String scopedKey(UUID tenantId, String key) {
        return tenantId + "::" + key;
    }

    private static String scopedWalletKey(UUID tenantId, UUID walletId) {
        return tenantId + "::" + walletId;
    }

    private static String scopedHolderKey(UUID tenantId, UUID holderId) {
        return tenantId + "::" + holderId;
    }
}
