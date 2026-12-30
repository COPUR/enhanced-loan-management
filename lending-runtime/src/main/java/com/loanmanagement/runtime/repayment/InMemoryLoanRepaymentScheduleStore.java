package com.loanmanagement.runtime.repayment;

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
 * Thread-safe in-memory store mirroring PostgreSQL RLS composite tenant keys,
 * unique (tenant_id, idempotency_key) guards, and optimistic locking.
 */
public class InMemoryLoanRepaymentScheduleStore implements LoanRepaymentScheduleStore {

    private final Map<String, LoanRepaymentLedgerRecord> loansByTenantKey = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> loanOwnerTenant = new ConcurrentHashMap<>();
    private final Map<String, RepaymentIdempotencyRecord> idempotencyByTenantKey = new ConcurrentHashMap<>();
    private final Map<UUID, List<RepaymentOutboxEvent>> outboxByTenant = new ConcurrentHashMap<>();

    public void seedLoan(LoanRepaymentLedgerRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        loansByTenantKey.put(compositeKey(record.tenantId(), record.loanId()), record);
        loanOwnerTenant.put(record.loanId(), record.tenantId());
    }

    @Override
    public Optional<LoanRepaymentLedgerRecord> findLoan(UUID tenantId, UUID loanId) {
        return Optional.ofNullable(loansByTenantKey.get(compositeKey(tenantId, loanId)));
    }

    @Override
    public boolean existsLoanInAnyTenant(UUID loanId) {
        return loanOwnerTenant.containsKey(loanId);
    }

    @Override
    public Optional<RepaymentIdempotencyRecord> findIdempotencyRecord(UUID tenantId, String idempotencyKey) {
        return Optional.ofNullable(idempotencyByTenantKey.get(tenantId + ":" + idempotencyKey));
    }

    @Override
    public synchronized LoanRepaymentLedgerRecord commitRepaymentAtomically(
            LoanRepaymentLedgerRecord updatedLoan,
            long expectedVersion,
            RepaymentIdempotencyRecord idempotencyRecord,
            RepaymentOutboxEvent outboxEvent
    ) {
        String loanKey = compositeKey(updatedLoan.tenantId(), updatedLoan.loanId());
        LoanRepaymentLedgerRecord existing = loansByTenantKey.get(loanKey);
        if (existing == null) {
            throw new SecurityException("Loan not accessible in tenant scope");
        }
        if (existing.version() != expectedVersion) {
            throw new OptimisticLockingFailureException(
                    "Stale loan version: expected " + expectedVersion + " but found " + existing.version()
            );
        }

        String idemKey = updatedLoan.tenantId() + ":" + idempotencyRecord.idempotencyKey();
        if (idempotencyByTenantKey.containsKey(idemKey)) {
            throw new IllegalStateException("Concurrent duplicate idempotency key: " + idempotencyRecord.idempotencyKey());
        }

        loansByTenantKey.put(loanKey, updatedLoan);
        idempotencyByTenantKey.put(idemKey, idempotencyRecord);
        outboxByTenant
                .computeIfAbsent(updatedLoan.tenantId(), ignored -> new ArrayList<>())
                .add(outboxEvent);
        return updatedLoan;
    }

    @Override
    public List<RepaymentOutboxEvent> findOutboxEvents(UUID tenantId) {
        List<RepaymentOutboxEvent> events = outboxByTenant.get(tenantId);
        return events == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(events));
    }

    private static String compositeKey(UUID tenantId, UUID loanId) {
        return tenantId + ":" + loanId;
    }
}
