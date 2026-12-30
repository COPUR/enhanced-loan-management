package com.loanmanagement.runtime.disbursement.recovery;

import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditConflictException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe in-memory recovery store mirroring PostgreSQL 17 FORCE RLS composite tenant keys,
 * unique (tenant_id, idempotency_key), append-only recovery attempt trail, dead-letter queue,
 * and transactional outbox persistence.
 */
public class InMemoryDisbursementRecoveryStore implements DisbursementRecoveryStore {

    private final Map<String, DisbursementRecoveryRecord> recordsByTenantRecovery = new ConcurrentHashMap<>();
    private final Map<String, DisbursementRecoveryRecord> recordsByTenantIdem = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> recoveryOwnerTenant = new ConcurrentHashMap<>();
    private final Map<String, DisbursementRecoveryDeadLetterRecord> deadLettersByTenantKey = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> deadLetterOwnerTenant = new ConcurrentHashMap<>();
    private final Map<String, List<DisbursementRecoveryAttempt>> attemptsByTenantRecovery = new ConcurrentHashMap<>();
    private final Map<UUID, List<DisbursementRecoveryOutboxEvent>> outboxByTenant = new ConcurrentHashMap<>();

    public void seedAttempt(DisbursementRecoveryAttempt attempt) {
        Objects.requireNonNull(attempt, "attempt must not be null");
        attemptsByTenantRecovery
                .computeIfAbsent(compositeKey(attempt.tenantId(), attempt.recoveryId()), ignored -> new ArrayList<>())
                .add(attempt);
    }

    @Override
    public Optional<DisbursementRecoveryRecord> findByIdempotencyKey(UUID tenantId, String idempotencyKey) {
        return Optional.ofNullable(recordsByTenantIdem.get(tenantId + ":" + idempotencyKey));
    }

    @Override
    public Optional<DisbursementRecoveryRecord> findRecovery(UUID tenantId, UUID recoveryId) {
        return Optional.ofNullable(recordsByTenantRecovery.get(compositeKey(tenantId, recoveryId)));
    }

    @Override
    public boolean existsRecoveryInAnyTenant(UUID recoveryId) {
        return recoveryOwnerTenant.containsKey(recoveryId);
    }

    @Override
    public Optional<DisbursementRecoveryDeadLetterRecord> findDeadLetter(UUID tenantId, UUID deadLetterId) {
        return Optional.ofNullable(deadLettersByTenantKey.get(compositeKey(tenantId, deadLetterId)));
    }

    @Override
    public boolean existsDeadLetterInAnyTenant(UUID deadLetterId) {
        return deadLetterOwnerTenant.containsKey(deadLetterId);
    }

    @Override
    public List<DisbursementRecoveryDeadLetterRecord> findDeadLetters(UUID tenantId) {
        List<DisbursementRecoveryDeadLetterRecord> result = new ArrayList<>();
        for (DisbursementRecoveryDeadLetterRecord record : deadLettersByTenantKey.values()) {
            if (record.tenantId().equals(tenantId)) {
                result.add(record);
            }
        }
        return Collections.unmodifiableList(result);
    }

    @Override
    public List<DisbursementRecoveryAttempt> findAttempts(UUID tenantId, UUID recoveryId) {
        List<DisbursementRecoveryAttempt> entries = attemptsByTenantRecovery.get(compositeKey(tenantId, recoveryId));
        return entries == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(entries));
    }

    @Override
    public List<DisbursementRecoveryOutboxEvent> findOutboxEvents(UUID tenantId) {
        List<DisbursementRecoveryOutboxEvent> events = outboxByTenant.get(tenantId);
        return events == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(events));
    }

    @Override
    public synchronized void commitRecoveryStateAtomically(
            DisbursementRecoveryRecord record,
            List<DisbursementRecoveryAttempt> newAttempts,
            DisbursementRecoveryDeadLetterRecord deadLetterOrNull,
            DisbursementRecoveryOutboxEvent outboxEvent
    ) {
        Objects.requireNonNull(record, "record must not be null");
        Objects.requireNonNull(newAttempts, "newAttempts must not be null");
        Objects.requireNonNull(outboxEvent, "outboxEvent must not be null");

        String idemKey = record.tenantId() + ":" + record.idempotencyKey();
        DisbursementRecoveryRecord existingIdem = recordsByTenantIdem.get(idemKey);
        if (existingIdem != null && !existingIdem.recoveryId().equals(record.recoveryId())) {
            throw new DisbursementAuditConflictException(
                    "Concurrent duplicate recovery idempotency key: " + record.idempotencyKey()
            );
        }

        String recoveryKey = compositeKey(record.tenantId(), record.recoveryId());
        recordsByTenantRecovery.put(recoveryKey, record);
        recordsByTenantIdem.put(idemKey, record);
        recoveryOwnerTenant.put(record.recoveryId(), record.tenantId());

        if (deadLetterOrNull != null) {
            deadLettersByTenantKey.put(
                    compositeKey(deadLetterOrNull.tenantId(), deadLetterOrNull.deadLetterId()),
                    deadLetterOrNull
            );
            deadLetterOwnerTenant.put(deadLetterOrNull.deadLetterId(), deadLetterOrNull.tenantId());
        }

        attemptsByTenantRecovery
                .computeIfAbsent(recoveryKey, ignored -> new ArrayList<>())
                .addAll(newAttempts);
        outboxByTenant
                .computeIfAbsent(record.tenantId(), ignored -> new ArrayList<>())
                .add(outboxEvent);
    }

    private static String compositeKey(UUID tenantId, UUID id) {
        return tenantId + ":" + id;
    }
}
