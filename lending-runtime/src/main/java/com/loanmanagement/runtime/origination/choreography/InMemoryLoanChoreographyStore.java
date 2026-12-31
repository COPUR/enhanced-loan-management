package com.loanmanagement.runtime.origination.choreography;

import org.springframework.dao.OptimisticLockingFailureException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe, tenant-isolated in-memory implementation of {@link LoanChoreographyStore}
 * enforcing optimistic locking and idempotency invariants.
 */
public class InMemoryLoanChoreographyStore implements LoanChoreographyStore {

    private record TenantRecordKey(UUID tenantId, UUID choreographyId) {
    }

    private record CommandKey(UUID tenantId, String commandScope, String idempotencyKey) {
    }

    private final Map<TenantRecordKey, LoanChoreographyRecord> records = new ConcurrentHashMap<>();
    private final Map<String, UUID> originationKeyIndex = new ConcurrentHashMap<>();
    private final Map<CommandKey, LoanChoreographyReceipt> commandReceipts = new ConcurrentHashMap<>();
    private final Map<CommandKey, String> commandFingerprints = new ConcurrentHashMap<>();
    private final Map<TenantRecordKey, List<LoanChoreographyTransitionEntry>> transitions = new ConcurrentHashMap<>();
    private final Map<UUID, List<LoanChoreographyOutboxEvent>> outboxEvents = new ConcurrentHashMap<>();

    @Override
    public Optional<LoanChoreographyRecord> findById(UUID tenantId, UUID choreographyId) {
        return Optional.ofNullable(records.get(new TenantRecordKey(tenantId, choreographyId)));
    }

    @Override
    public Optional<LoanChoreographyRecord> findByOriginationIdempotencyKey(UUID tenantId, String idempotencyKey) {
        UUID choreographyId = originationKeyIndex.get(tenantId + "|" + idempotencyKey);
        if (choreographyId == null) {
            return Optional.empty();
        }
        return findById(tenantId, choreographyId);
    }

    @Override
    public Optional<LoanChoreographyReceipt> findCommandReceipt(
            UUID tenantId,
            String commandScope,
            String idempotencyKey
    ) {
        return Optional.ofNullable(commandReceipts.get(new CommandKey(tenantId, commandScope, idempotencyKey)));
    }

    @Override
    public Optional<String> findCommandFingerprint(
            UUID tenantId,
            String commandScope,
            String idempotencyKey
    ) {
        return Optional.ofNullable(commandFingerprints.get(new CommandKey(tenantId, commandScope, idempotencyKey)));
    }

    @Override
    public synchronized void saveOrigination(
            LoanChoreographyRecord record,
            LoanChoreographyTransitionEntry entry,
            LoanChoreographyOutboxEvent outboxEvent,
            String commandScope,
            String idempotencyKey,
            String payloadFingerprint,
            LoanChoreographyReceipt receipt
    ) {
        TenantRecordKey key = new TenantRecordKey(record.tenantId(), record.choreographyId());
        records.put(key, record);
        originationKeyIndex.put(record.tenantId() + "|" + record.originationIdempotencyKey(), record.choreographyId());

        CommandKey commandKey = new CommandKey(record.tenantId(), commandScope, idempotencyKey);
        commandReceipts.put(commandKey, receipt);
        commandFingerprints.put(commandKey, payloadFingerprint);

        transitions.computeIfAbsent(key, ignored -> new ArrayList<>()).add(entry);
        outboxEvents.computeIfAbsent(record.tenantId(), ignored -> new ArrayList<>()).add(outboxEvent);
    }

    @Override
    public synchronized void saveTransition(
            LoanChoreographyRecord updatedRecord,
            long expectedVersion,
            LoanChoreographyTransitionEntry entry,
            LoanChoreographyOutboxEvent outboxEvent,
            String commandScope,
            String idempotencyKey,
            String payloadFingerprint,
            LoanChoreographyReceipt receipt
    ) {
        TenantRecordKey key = new TenantRecordKey(updatedRecord.tenantId(), updatedRecord.choreographyId());
        LoanChoreographyRecord current = records.get(key);
        if (current == null) {
            throw new IllegalArgumentException(
                    "Loan choreography record not found for tenant=" + updatedRecord.tenantId()
                            + " id=" + updatedRecord.choreographyId()
            );
        }
        if (current.version() != expectedVersion) {
            throw new OptimisticLockingFailureException(
                    "Stale choreography version: expected=" + expectedVersion + " actual=" + current.version()
            );
        }
        records.put(key, updatedRecord);

        CommandKey commandKey = new CommandKey(updatedRecord.tenantId(), commandScope, idempotencyKey);
        commandReceipts.put(commandKey, receipt);
        commandFingerprints.put(commandKey, payloadFingerprint);

        transitions.computeIfAbsent(key, ignored -> new ArrayList<>()).add(entry);
        outboxEvents.computeIfAbsent(updatedRecord.tenantId(), ignored -> new ArrayList<>()).add(outboxEvent);
    }

    @Override
    public List<LoanChoreographyTransitionEntry> findTransitions(UUID tenantId, UUID choreographyId) {
        List<LoanChoreographyTransitionEntry> entries = transitions.get(new TenantRecordKey(tenantId, choreographyId));
        if (entries == null) {
            return List.of();
        }
        return Collections.unmodifiableList(new ArrayList<>(entries));
    }

    @Override
    public List<LoanChoreographyOutboxEvent> findOutboxEvents(UUID tenantId) {
        List<LoanChoreographyOutboxEvent> events = outboxEvents.get(tenantId);
        if (events == null) {
            return List.of();
        }
        return Collections.unmodifiableList(new ArrayList<>(events));
    }
}
