package com.loanmanagement.runtime.repayment.concurrency;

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
 * Thread-safe in-memory concurrency store mirroring PostgreSQL 17 FORCE RLS composite tenant keys,
 * unique (tenant_id, idempotency_key), append-only event log, and transactional outbox.
 */
public class InMemoryRepaymentConcurrencyStore implements RepaymentConcurrencyStore {

    private final Map<String, RepaymentConcurrencyRecord> recordsByTenantIdem = new ConcurrentHashMap<>();
    private final Map<String, List<RepaymentConcurrencyEvent>> eventsByTenantLoan = new ConcurrentHashMap<>();
    private final Map<UUID, List<RepaymentConcurrencyOutboxEvent>> outboxByTenant = new ConcurrentHashMap<>();

    @Override
    public Optional<RepaymentConcurrencyRecord> findRecordByIdempotencyKey(UUID tenantId, String idempotencyKey) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        return Optional.ofNullable(recordsByTenantIdem.get(compositeKey(tenantId, idempotencyKey)));
    }

    @Override
    public List<RepaymentConcurrencyEvent> findEvents(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        List<RepaymentConcurrencyEvent> events = eventsByTenantLoan.get(compositeKey(tenantId, loanId));
        return events == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(events));
    }

    @Override
    public List<RepaymentConcurrencyOutboxEvent> findOutboxEvents(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        List<RepaymentConcurrencyOutboxEvent> events = outboxByTenant.get(tenantId);
        return events == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(events));
    }

    @Override
    public synchronized void commitConcurrencyTransitionAtomically(
            RepaymentConcurrencyRecord recordOrNull,
            RepaymentConcurrencyEvent event,
            RepaymentConcurrencyOutboxEvent outboxEventOrNull
    ) {
        Objects.requireNonNull(event, "event must not be null");
        if (recordOrNull != null) {
            String key = compositeKey(recordOrNull.tenantId(), recordOrNull.idempotencyKey());
            if (recordsByTenantIdem.containsKey(key)) {
                throw new RepaymentAuditConflictException(
                        "Concurrent duplicate concurrency record for idempotency key: " + recordOrNull.idempotencyKey()
                );
            }
            recordsByTenantIdem.put(key, recordOrNull);
        }
        eventsByTenantLoan
                .computeIfAbsent(compositeKey(event.tenantId(), event.loanId()), ignored -> new ArrayList<>())
                .add(event);
        if (outboxEventOrNull != null) {
            outboxByTenant
                    .computeIfAbsent(outboxEventOrNull.tenantId(), ignored -> new ArrayList<>())
                    .add(outboxEventOrNull);
        }
    }

    public synchronized void appendRawEventForTest(RepaymentConcurrencyEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        eventsByTenantLoan
                .computeIfAbsent(compositeKey(event.tenantId(), event.loanId()), ignored -> new ArrayList<>())
                .add(event);
    }

    private static String compositeKey(UUID tenantId, Object second) {
        return tenantId + ":" + second;
    }
}
