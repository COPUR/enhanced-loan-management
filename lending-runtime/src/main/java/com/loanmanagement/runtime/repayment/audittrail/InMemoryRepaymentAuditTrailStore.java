package com.loanmanagement.runtime.repayment.audittrail;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe in-memory implementation of {@link RepaymentAuditTrailStore} enforcing strict
 * tenant isolation, monotonic trail sequence numbers, monotonic checkpoint numbers, and
 * atomic record/checkpoint + outbox appends.
 */
public class InMemoryRepaymentAuditTrailStore implements RepaymentAuditTrailStore {

    private record TenantLoanKey(UUID tenantId, UUID loanId) {
    }

    private final Map<TenantLoanKey, List<RepaymentAuditTrailRecord>> trailRecords = new ConcurrentHashMap<>();
    private final Map<TenantLoanKey, List<RepaymentAuditCheckpoint>> checkpoints = new ConcurrentHashMap<>();
    private final Map<UUID, List<RepaymentAuditTrailOutboxEvent>> outboxByTenant = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> loanTenantOwner = new ConcurrentHashMap<>();

    @Override
    public synchronized List<RepaymentAuditTrailRecord> findTrailRecords(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        List<RepaymentAuditTrailRecord> list = trailRecords.get(new TenantLoanKey(tenantId, loanId));
        return list == null ? List.of() : List.copyOf(list);
    }

    @Override
    public synchronized List<RepaymentAuditCheckpoint> findCheckpoints(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        List<RepaymentAuditCheckpoint> list = checkpoints.get(new TenantLoanKey(tenantId, loanId));
        return list == null ? List.of() : List.copyOf(list);
    }

    @Override
    public synchronized List<RepaymentAuditTrailOutboxEvent> findOutboxEvents(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        List<RepaymentAuditTrailOutboxEvent> list = outboxByTenant.get(tenantId);
        return list == null ? List.of() : List.copyOf(list);
    }

    @Override
    public synchronized boolean existsTrailInAnyTenant(UUID loanId) {
        Objects.requireNonNull(loanId, "loanId must not be null");
        return loanTenantOwner.containsKey(loanId);
    }

    @Override
    public synchronized void appendTrailRecordAtomically(
            RepaymentAuditTrailRecord record,
            RepaymentAuditTrailOutboxEvent outboxEvent
    ) {
        Objects.requireNonNull(record, "record must not be null");
        Objects.requireNonNull(outboxEvent, "outboxEvent must not be null");
        assertTenantOwnership(record.tenantId(), record.loanId());

        TenantLoanKey key = new TenantLoanKey(record.tenantId(), record.loanId());
        List<RepaymentAuditTrailRecord> existing = trailRecords.computeIfAbsent(key, ignored -> new ArrayList<>());
        long expectedSeq = existing.size() + 1L;
        if (record.trailSequence() != expectedSeq) {
            throw new IllegalStateException(
                    "Non-monotonic trailSequence: expected " + expectedSeq + " but got " + record.trailSequence()
            );
        }
        existing.add(record);
        loanTenantOwner.put(record.loanId(), record.tenantId());
        outboxByTenant.computeIfAbsent(record.tenantId(), ignored -> new ArrayList<>()).add(outboxEvent);
    }

    @Override
    public synchronized void sealCheckpointAtomically(
            RepaymentAuditCheckpoint checkpoint,
            RepaymentAuditTrailRecord sealRecord,
            RepaymentAuditTrailOutboxEvent outboxEvent
    ) {
        Objects.requireNonNull(checkpoint, "checkpoint must not be null");
        Objects.requireNonNull(sealRecord, "sealRecord must not be null");
        Objects.requireNonNull(outboxEvent, "outboxEvent must not be null");
        if (!checkpoint.tenantId().equals(sealRecord.tenantId()) || !checkpoint.loanId().equals(sealRecord.loanId())) {
            throw new IllegalArgumentException("Checkpoint and seal record must reference the same tenant and loan");
        }
        assertTenantOwnership(checkpoint.tenantId(), checkpoint.loanId());

        TenantLoanKey key = new TenantLoanKey(checkpoint.tenantId(), checkpoint.loanId());
        List<RepaymentAuditCheckpoint> existingCheckpoints =
                checkpoints.computeIfAbsent(key, ignored -> new ArrayList<>());
        long expectedCpNum = existingCheckpoints.size() + 1L;
        if (checkpoint.checkpointNumber() != expectedCpNum) {
            throw new IllegalStateException(
                    "Non-monotonic checkpointNumber: expected " + expectedCpNum
                            + " but got " + checkpoint.checkpointNumber()
            );
        }

        List<RepaymentAuditTrailRecord> existingRecords =
                trailRecords.computeIfAbsent(key, ignored -> new ArrayList<>());
        long expectedSeq = existingRecords.size() + 1L;
        if (sealRecord.trailSequence() != expectedSeq) {
            throw new IllegalStateException(
                    "Non-monotonic sealRecord trailSequence: expected " + expectedSeq
                            + " but got " + sealRecord.trailSequence()
            );
        }

        existingCheckpoints.add(checkpoint);
        existingRecords.add(sealRecord);
        loanTenantOwner.put(checkpoint.loanId(), checkpoint.tenantId());
        outboxByTenant.computeIfAbsent(checkpoint.tenantId(), ignored -> new ArrayList<>()).add(outboxEvent);
    }

    synchronized void replaceRecordForTamperTest(
            UUID tenantId,
            UUID loanId,
            int index,
            RepaymentAuditTrailRecord tampered
    ) {
        List<RepaymentAuditTrailRecord> list = trailRecords.get(new TenantLoanKey(tenantId, loanId));
        if (list == null || index < 0 || index >= list.size()) {
            throw new IllegalArgumentException("No audit trail record at index " + index);
        }
        list.set(index, Objects.requireNonNull(tampered, "tampered must not be null"));
    }

    synchronized void replaceCheckpointForTamperTest(
            UUID tenantId,
            UUID loanId,
            int index,
            RepaymentAuditCheckpoint tampered
    ) {
        List<RepaymentAuditCheckpoint> list = checkpoints.get(new TenantLoanKey(tenantId, loanId));
        if (list == null || index < 0 || index >= list.size()) {
            throw new IllegalArgumentException("No audit checkpoint at index " + index);
        }
        list.set(index, Objects.requireNonNull(tampered, "tampered must not be null"));
    }

    private void assertTenantOwnership(UUID tenantId, UUID loanId) {
        UUID owner = loanTenantOwner.get(loanId);
        if (owner != null && !owner.equals(tenantId)) {
            throw new SecurityException("Cross-tenant access denied for loan " + loanId);
        }
    }

    public synchronized int totalOutboxCount() {
        return outboxByTenant.values().stream()
                .mapToInt(List::size)
                .sum();
    }

    public List<RepaymentAuditTrailOutboxEvent> immutableOutboxSnapshot(UUID tenantId) {
        return Collections.unmodifiableList(findOutboxEvents(tenantId));
    }
}
