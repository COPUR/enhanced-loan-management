package com.loanmanagement.runtime.repayment.idempotency;

import org.springframework.dao.OptimisticLockingFailureException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe, tenant-isolated in-memory adapter for {@link RepaymentIdempotencyStore}
 * enforcing UNIQUE (tenant_id, idempotency_key) and optimistic lock version checks.
 */
public final class InMemoryRepaymentIdempotencyStore implements RepaymentIdempotencyStore {

    private final Map<String, RepaymentIdempotencyRecord> recordsByTenantKey = new ConcurrentHashMap<>();
    private final Map<String, RepaymentIdempotencyRecord> recordsByTenantId = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> ownerTenantByRecordId = new ConcurrentHashMap<>();
    private final Map<String, List<RepaymentIdempotencyEvent>> eventsByTenantRecord = new ConcurrentHashMap<>();
    private final Map<UUID, List<RepaymentIdempotencyOutboxEvent>> outboxByTenant = new ConcurrentHashMap<>();

    public synchronized void seedRecord(
            RepaymentIdempotencyRecord record,
            List<RepaymentIdempotencyEvent> initialEvents
    ) {
        Objects.requireNonNull(record, "record must not be null");
        Objects.requireNonNull(initialEvents, "initialEvents must not be null");
        String tenantKey = keyForKey(record.tenantId(), record.idempotencyKey());
        String tenantRecordKey = keyForId(record.tenantId(), record.recordId());
        recordsByTenantKey.put(tenantKey, record);
        recordsByTenantId.put(tenantRecordKey, record);
        ownerTenantByRecordId.put(record.recordId(), record.tenantId());
        eventsByTenantRecord.put(tenantRecordKey, new ArrayList<>(initialEvents));
    }

    public synchronized void replaceEventForTamperTest(
            UUID tenantId,
            UUID recordId,
            int index,
            RepaymentIdempotencyEvent tampered
    ) {
        List<RepaymentIdempotencyEvent> list = eventsByTenantRecord.get(keyForId(tenantId, recordId));
        if (list == null || index < 0 || index >= list.size()) {
            throw new IllegalArgumentException("Invalid tamper test index: " + index);
        }
        list.set(index, tampered);
    }

    @Override
    public synchronized Optional<RepaymentIdempotencyRecord> findByKey(UUID tenantId, String idempotencyKey) {
        return Optional.ofNullable(recordsByTenantKey.get(keyForKey(tenantId, idempotencyKey)));
    }

    @Override
    public synchronized Optional<RepaymentIdempotencyRecord> findById(UUID tenantId, UUID recordId) {
        return Optional.ofNullable(recordsByTenantId.get(keyForId(tenantId, recordId)));
    }

    @Override
    public synchronized boolean existsRecordInAnyTenant(UUID recordId) {
        return ownerTenantByRecordId.containsKey(recordId);
    }

    @Override
    public synchronized boolean tryAcquireClaim(
            RepaymentIdempotencyRecord claimRecord,
            RepaymentIdempotencyEvent claimEvent,
            RepaymentIdempotencyOutboxEvent outboxEvent
    ) {
        String tenantKey = keyForKey(claimRecord.tenantId(), claimRecord.idempotencyKey());
        if (recordsByTenantKey.containsKey(tenantKey)) {
            return false;
        }
        String tenantRecordKey = keyForId(claimRecord.tenantId(), claimRecord.recordId());
        recordsByTenantKey.put(tenantKey, claimRecord);
        recordsByTenantId.put(tenantRecordKey, claimRecord);
        ownerTenantByRecordId.put(claimRecord.recordId(), claimRecord.tenantId());
        eventsByTenantRecord.computeIfAbsent(tenantRecordKey, k -> new ArrayList<>()).add(claimEvent);
        outboxByTenant.computeIfAbsent(claimRecord.tenantId(), k -> new ArrayList<>()).add(outboxEvent);
        return true;
    }

    @Override
    public synchronized RepaymentIdempotencyRecord commitTransitionAtomically(
            RepaymentIdempotencyRecord updatedRecord,
            long expectedVersion,
            RepaymentIdempotencyEvent event,
            RepaymentIdempotencyOutboxEvent outboxEvent
    ) {
        String tenantRecordKey = keyForId(updatedRecord.tenantId(), updatedRecord.recordId());
        RepaymentIdempotencyRecord current = recordsByTenantId.get(tenantRecordKey);
        if (current == null) {
            throw new IllegalArgumentException("Idempotency record not found: " + updatedRecord.recordId());
        }
        if (current.version() != expectedVersion) {
            throw new OptimisticLockingFailureException(
                    "Stale idempotency record version: expected " + expectedVersion + " but was " + current.version()
            );
        }
        String tenantKey = keyForKey(updatedRecord.tenantId(), updatedRecord.idempotencyKey());
        recordsByTenantKey.put(tenantKey, updatedRecord);
        recordsByTenantId.put(tenantRecordKey, updatedRecord);
        eventsByTenantRecord.computeIfAbsent(tenantRecordKey, k -> new ArrayList<>()).add(event);
        outboxByTenant.computeIfAbsent(updatedRecord.tenantId(), k -> new ArrayList<>()).add(outboxEvent);
        return updatedRecord;
    }

    @Override
    public synchronized RepaymentIdempotencyRecord recordRejectedAuditEvent(
            RepaymentIdempotencyRecord updatedRecord,
            long expectedVersion,
            RepaymentIdempotencyEvent rejectionEvent
    ) {
        String tenantRecordKey = keyForId(updatedRecord.tenantId(), updatedRecord.recordId());
        RepaymentIdempotencyRecord current = recordsByTenantId.get(tenantRecordKey);
        if (current == null) {
            throw new IllegalArgumentException("Idempotency record not found: " + updatedRecord.recordId());
        }
        if (current.version() != expectedVersion) {
            throw new OptimisticLockingFailureException(
                    "Stale idempotency record version: expected " + expectedVersion + " but was " + current.version()
            );
        }
        String tenantKey = keyForKey(updatedRecord.tenantId(), updatedRecord.idempotencyKey());
        recordsByTenantKey.put(tenantKey, updatedRecord);
        recordsByTenantId.put(tenantRecordKey, updatedRecord);
        eventsByTenantRecord.computeIfAbsent(tenantRecordKey, k -> new ArrayList<>()).add(rejectionEvent);
        return updatedRecord;
    }

    @Override
    public synchronized List<RepaymentIdempotencyEvent> findEvents(UUID tenantId, UUID recordId) {
        List<RepaymentIdempotencyEvent> list = eventsByTenantRecord.get(keyForId(tenantId, recordId));
        return list == null ? List.of() : List.copyOf(list);
    }

    @Override
    public synchronized List<RepaymentIdempotencyOutboxEvent> findOutboxEvents(UUID tenantId) {
        List<RepaymentIdempotencyOutboxEvent> list = outboxByTenant.get(tenantId);
        return list == null ? List.of() : List.copyOf(list);
    }

    private static String keyForKey(UUID tenantId, String idempotencyKey) {
        return tenantId + "::KEY::" + idempotencyKey;
    }

    private static String keyForId(UUID tenantId, UUID recordId) {
        return tenantId + "::ID::" + recordId;
    }
}
