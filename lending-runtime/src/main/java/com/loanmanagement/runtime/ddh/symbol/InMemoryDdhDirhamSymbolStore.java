package com.loanmanagement.runtime.ddh.symbol;

import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Thread-safe, tenant-partitioned store for ELMS-71 Digital Dirham statements with query-budget instrumentation.
 */
@Repository
public class InMemoryDdhDirhamSymbolStore implements DdhDirhamSymbolStore {

    private final Map<String, DdhStatementRecord> statements = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> statementTenants = new ConcurrentHashMap<>();
    private final Map<String, StoredSymbolIdempotency> idempotency = new ConcurrentHashMap<>();
    private final Map<String, List<DdhSymbolAuditEntry>> audits = new ConcurrentHashMap<>();
    private final Map<UUID, List<DdhSymbolOutboxEvent>> outbox = new ConcurrentHashMap<>();
    private final AtomicInteger queryCounter = new AtomicInteger();

    public int resetAndReadQueryCount() {
        return queryCounter.getAndSet(0);
    }

    public int currentQueryCount() {
        return queryCounter.get();
    }

    @Override
    public Optional<DdhStatementRecord> findStatement(UUID tenantId, UUID statementId) {
        queryCounter.incrementAndGet();
        return Optional.ofNullable(statements.get(tenantId + ":" + statementId));
    }

    @Override
    public List<DdhStatementRecord> findStatementsByHolder(UUID tenantId, UUID holderId, int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be >= 1");
        }
        queryCounter.incrementAndGet();
        List<DdhStatementRecord> matching = new ArrayList<>();
        for (DdhStatementRecord record : statements.values()) {
            if (record.tenantId().equals(tenantId) && record.holderId().equals(holderId)) {
                matching.add(record);
            }
        }
        matching.sort(Comparator.comparing(DdhStatementRecord::issuedAt)
                .thenComparing(DdhStatementRecord::statementId));
        if (matching.size() > limit) {
            return List.copyOf(matching.subList(0, limit));
        }
        return List.copyOf(matching);
    }

    @Override
    public boolean existsStatementAnyTenant(UUID statementId) {
        queryCounter.incrementAndGet();
        return statementTenants.containsKey(statementId);
    }

    @Override
    public Optional<StoredSymbolIdempotency> findIdempotency(UUID tenantId, String idempotencyKey) {
        queryCounter.incrementAndGet();
        return Optional.ofNullable(idempotency.get(tenantId + ":" + idempotencyKey));
    }

    @Override
    public List<DdhSymbolAuditEntry> findAuditEntries(UUID tenantId, UUID holderId) {
        queryCounter.incrementAndGet();
        List<DdhSymbolAuditEntry> entries = audits.get(tenantId + ":" + holderId);
        return entries == null ? List.of() : List.copyOf(entries);
    }

    @Override
    public List<DdhSymbolOutboxEvent> findOutboxEvents(UUID tenantId) {
        List<DdhSymbolOutboxEvent> events = outbox.get(tenantId);
        return events == null ? List.of() : List.copyOf(events);
    }

    @Override
    public synchronized void commitTransition(
            DdhStatementRecord statement,
            DdhSymbolAuditEntry auditEntry,
            DdhSymbolOutboxEvent outboxEvent,
            StoredSymbolIdempotency storedIdempotency
    ) {
        queryCounter.incrementAndGet();
        statements.put(statement.tenantId() + ":" + statement.statementId(), statement);
        statementTenants.put(statement.statementId(), statement.tenantId());
        audits.computeIfAbsent(statement.tenantId() + ":" + statement.holderId(), k -> new ArrayList<>())
                .add(auditEntry);
        outbox.computeIfAbsent(statement.tenantId(), k -> new ArrayList<>())
                .add(outboxEvent);
        idempotency.put(storedIdempotency.tenantId() + ":" + storedIdempotency.idempotencyKey(), storedIdempotency);
    }
}
