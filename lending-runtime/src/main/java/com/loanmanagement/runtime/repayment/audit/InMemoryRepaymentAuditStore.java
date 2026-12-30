package com.loanmanagement.runtime.repayment.audit;

import org.springframework.dao.OptimisticLockingFailureException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe in-memory store mirroring PostgreSQL FORCE RLS composite tenant keys,
 * unique (tenant_id, idempotency_key) guards, append-only audit trail, and optimistic locking.
 */
public class InMemoryRepaymentAuditStore implements RepaymentAuditStore {

    private final Map<String, RepaymentAuditLedgerState> loansByTenantKey = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> loanOwnerTenant = new ConcurrentHashMap<>();
    private final Map<String, StoredRepaymentAuditIdempotency> idempotencyByTenantKey = new ConcurrentHashMap<>();
    private final Map<String, List<RepaymentAuditEntry>> auditTrailByTenantLoan = new ConcurrentHashMap<>();
    private final Map<UUID, List<RepaymentAuditOutboxEvent>> outboxByTenant = new ConcurrentHashMap<>();

    public void seedLoan(RepaymentAuditLedgerState state) {
        Objects.requireNonNull(state, "state must not be null");
        loansByTenantKey.put(compositeKey(state.tenantId(), state.loanId()), state);
        loanOwnerTenant.put(state.loanId(), state.tenantId());
    }

    public void seedAuditEntry(RepaymentAuditEntry entry) {
        Objects.requireNonNull(entry, "entry must not be null");
        auditTrailByTenantLoan
                .computeIfAbsent(compositeKey(entry.tenantId(), entry.loanId()), ignored -> new ArrayList<>())
                .add(entry);
    }

    @Override
    public Optional<RepaymentAuditLedgerState> findLoan(UUID tenantId, UUID loanId) {
        return Optional.ofNullable(loansByTenantKey.get(compositeKey(tenantId, loanId)));
    }

    @Override
    public boolean existsLoanInAnyTenant(UUID loanId) {
        return loanOwnerTenant.containsKey(loanId);
    }

    @Override
    public Optional<StoredRepaymentAuditIdempotency> findIdempotency(UUID tenantId, String idempotencyKey) {
        return Optional.ofNullable(idempotencyByTenantKey.get(tenantId + ":" + idempotencyKey));
    }

    @Override
    public synchronized RepaymentAuditLedgerState commitAuditedTransitionAtomically(
            RepaymentAuditLedgerState updatedState,
            long expectedVersion,
            StoredRepaymentAuditIdempotency idempotencyToStoreOrNull,
            RepaymentAuditEntry auditEntry,
            RepaymentAuditOutboxEvent outboxEvent
    ) {
        String loanKey = compositeKey(updatedState.tenantId(), updatedState.loanId());
        RepaymentAuditLedgerState existing = loansByTenantKey.get(loanKey);
        if (existing == null) {
            throw new SecurityException("Loan not accessible in tenant scope");
        }
        if (existing.version() != expectedVersion) {
            throw new OptimisticLockingFailureException(
                    "Stale loan version: expected " + expectedVersion + " but found " + existing.version()
            );
        }

        if (idempotencyToStoreOrNull != null) {
            String idemKey = updatedState.tenantId() + ":" + idempotencyToStoreOrNull.idempotencyKey();
            if (idempotencyByTenantKey.containsKey(idemKey)) {
                throw new RepaymentAuditConflictException(
                        "Concurrent duplicate idempotency key: " + idempotencyToStoreOrNull.idempotencyKey()
                );
            }
            idempotencyByTenantKey.put(idemKey, idempotencyToStoreOrNull);
        }

        loansByTenantKey.put(loanKey, updatedState);
        auditTrailByTenantLoan
                .computeIfAbsent(loanKey, ignored -> new ArrayList<>())
                .add(auditEntry);
        outboxByTenant
                .computeIfAbsent(updatedState.tenantId(), ignored -> new ArrayList<>())
                .add(outboxEvent);
        return updatedState;
    }

    @Override
    public List<RepaymentAuditEntry> findAuditTrail(UUID tenantId, UUID loanId) {
        List<RepaymentAuditEntry> entries = auditTrailByTenantLoan.get(compositeKey(tenantId, loanId));
        return entries == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(entries));
    }

    @Override
    public List<RepaymentAuditOutboxEvent> findOutboxEvents(UUID tenantId) {
        List<RepaymentAuditOutboxEvent> events = outboxByTenant.get(tenantId);
        return events == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(events));
    }

    private static String compositeKey(UUID tenantId, UUID loanId) {
        return tenantId + ":" + loanId;
    }
}
