package com.loanmanagement.runtime.repayment.recovery;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditConflictException;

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
public class InMemoryRepaymentRecoveryStore implements RepaymentRecoveryStore {

    private final Map<String, RepaymentRecoveryRecord> recordsByTenantRecovery = new ConcurrentHashMap<>();
    private final Map<String, RepaymentRecoveryRecord> recordsByTenantIdem = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> recoveryOwnerTenant = new ConcurrentHashMap<>();
    private final Map<String, RepaymentRecoveryDeadLetterRecord> deadLettersByTenantKey = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> deadLetterOwnerTenant = new ConcurrentHashMap<>();
    private final Map<String, List<RepaymentRecoveryAttempt>> attemptsByTenantRecovery = new ConcurrentHashMap<>();
    private final Map<UUID, List<RepaymentRecoveryOutboxEvent>> outboxByTenant = new ConcurrentHashMap<>();

    public void seedAttempt(RepaymentRecoveryAttempt attempt) {
        Objects.requireNonNull(attempt, "attempt must not be null");
        attemptsByTenantRecovery
                .computeIfAbsent(compositeKey(attempt.tenantId(), attempt.recoveryId()), ignored -> new ArrayList<>())
                .add(attempt);
    }

    @Override
    public Optional<RepaymentRecoveryRecord> findByIdempotencyKey(UUID tenantId, String idempotencyKey) {
        return Optional.ofNullable(recordsByTenantIdem.get(tenantId + ":" + idempotencyKey));
    }

    @Override
    public Optional<RepaymentRecoveryRecord> findRecovery(UUID tenantId, UUID recoveryId) {
        return Optional.ofNullable(recordsByTenantRecovery.get(compositeKey(tenantId, recoveryId)));
    }

    @Override
    public boolean existsRecoveryInAnyTenant(UUID recoveryId) {
        return recoveryOwnerTenant.containsKey(recoveryId);
    }

    @Override
    public Optional<RepaymentRecoveryDeadLetterRecord> findDeadLetter(UUID tenantId, UUID deadLetterId) {
        return Optional.ofNullable(deadLettersByTenantKey.get(compositeKey(tenantId, deadLetterId)));
    }

    @Override
    public boolean existsDeadLetterInAnyTenant(UUID deadLetterId) {
        return deadLetterOwnerTenant.containsKey(deadLetterId);
    }

    @Override
    public List<RepaymentRecoveryDeadLetterRecord> findDeadLetters(UUID tenantId) {
        List<RepaymentRecoveryDeadLetterRecord> result = new ArrayList<>();
        for (RepaymentRecoveryDeadLetterRecord record : deadLettersByTenantKey.values()) {
            if (record.tenantId().equals(tenantId)) {
                result.add(record);
            }
        }
        return Collections.unmodifiableList(result);
    }

    @Override
    public List<RepaymentRecoveryAttempt> findAttempts(UUID tenantId, UUID recoveryId) {
        List<RepaymentRecoveryAttempt> entries = attemptsByTenantRecovery.get(compositeKey(tenantId, recoveryId));
        return entries == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(entries));
    }

    @Override
    public List<RepaymentRecoveryOutboxEvent> findOutboxEvents(UUID tenantId) {
        List<RepaymentRecoveryOutboxEvent> events = outboxByTenant.get(tenantId);
        return events == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(events));
    }

    @Override
    public synchronized void commitRecoveryStateAtomically(
            RepaymentRecoveryRecord record,
            List<RepaymentRecoveryAttempt> newAttempts,
            RepaymentRecoveryDeadLetterRecord deadLetterOrNull,
            RepaymentRecoveryOutboxEvent outboxEvent
    ) {
        Objects.requireNonNull(record, "record must not be null");
        Objects.requireNonNull(newAttempts, "newAttempts must not be null");
        Objects.requireNonNull(outboxEvent, "outboxEvent must not be null");

        String idemKey = record.tenantId() + ":" + record.idempotencyKey();
        RepaymentRecoveryRecord existingIdem = recordsByTenantIdem.get(idemKey);
        if (existingIdem != null && !existingIdem.recoveryId().equals(record.recoveryId())) {
            throw new RepaymentAuditConflictException(
                    "Concurrent duplicate recovery idempotency key: " + record.idempotencyKey()
            );
        }

        String recoveryKey = compositeKey(record.tenantId(), record.recoveryId());
        recordsByTenantRecovery.put(recoveryKey, record);
        recordsByTenantIdem.put(idemKey, record);
        recoveryOwnerTenant.put(record.recoveryId(), record.tenantId());

        if (deadLetterOrNull != null) {
            deadLettersByTenantKey.put(compositeKey(deadLetterOrNull.tenantId(), deadLetterOrNull.deadLetterId()), deadLetterOrNull);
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
