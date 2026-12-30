package com.loanmanagement.runtime.repayment;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.OptimisticLockingFailureException;

/**
 * Thread-safe in-memory store enforcing fail-closed tenant isolation and optimistic locking.
 */
public final class InMemoryLoanRepaymentScheduleStore implements LoanRepaymentScheduleStore {

    private final Map<UUID, LoanRepaymentLedgerRecord> loans = new HashMap<>();
    private final Map<String, RepaymentIdempotencyRecord> idempotencyRecords = new HashMap<>();
    private final Map<UUID, List<RepaymentOutboxEvent>> outboxByTenant = new HashMap<>();

    @Override
    public synchronized Optional<LoanRepaymentLedgerRecord> findLoan(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(loanId, "loanId is required");
        LoanRepaymentLedgerRecord record = loans.get(loanId);
        if (record == null) {
            return Optional.empty();
        }
        if (!record.tenantId().equals(tenantId)) {
            throw new SecurityException("Tenant isolation violation for loan " + loanId);
        }
        return Optional.of(record);
    }

    @Override
    public synchronized void saveLoan(LoanRepaymentLedgerRecord record) {
        Objects.requireNonNull(record, "record is required");
        loans.put(record.loanId(), record);
    }

    @Override
    public synchronized void saveLoanWithOptimisticLock(
            LoanRepaymentLedgerRecord updatedRecord, long expectedVersion) {
        Objects.requireNonNull(updatedRecord, "updatedRecord is required");
        LoanRepaymentLedgerRecord existing = loans.get(updatedRecord.loanId());
        if (existing == null) {
            throw new IllegalStateException("Loan not found for optimistic lock update");
        }
        if (!existing.tenantId().equals(updatedRecord.tenantId())) {
            throw new SecurityException("Tenant isolation violation during optimistic lock update");
        }
        if (existing.version() != expectedVersion) {
            throw new OptimisticLockingFailureException(
                    "Stale loan version: expected " + expectedVersion + " but found " + existing.version());
        }
        loans.put(updatedRecord.loanId(), updatedRecord);
    }

    @Override
    public synchronized Optional<RepaymentIdempotencyRecord> findIdempotency(
            UUID tenantId, String idempotencyKey) {
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey is required");
        return Optional.ofNullable(idempotencyRecords.get(tenantId + ":" + idempotencyKey));
    }

    @Override
    public synchronized void saveIdempotency(RepaymentIdempotencyRecord record) {
        Objects.requireNonNull(record, "record is required");
        idempotencyRecords.put(record.tenantId() + ":" + record.idempotencyKey(), record);
    }

    @Override
    public synchronized void appendOutbox(RepaymentOutboxEvent event) {
        Objects.requireNonNull(event, "event is required");
        outboxByTenant.computeIfAbsent(event.tenantId(), ignored -> new ArrayList<>()).add(event);
    }

    @Override
    public synchronized List<RepaymentOutboxEvent> listOutbox(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId is required");
        return List.copyOf(outboxByTenant.getOrDefault(tenantId, List.of()));
    }
}
