package com.loanmanagement.runtime.disbursement;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.dao.OptimisticLockingFailureException;

/**
 * Thread-safe in-memory disbursement store enforcing tenant isolation and optimistic locking.
 */
public final class InMemoryLoanDisbursementStore implements LoanDisbursementStore {

    private final Map<UUID, LoanDisbursementAccountRecord> loans = new HashMap<>();
    private final Map<String, DisbursementIdempotencyRecord> idempotencyRecords = new HashMap<>();
    private final Map<String, List<DoubleEntryLedgerPosting>> ledgerByTenantLoan = new HashMap<>();
    private final Map<UUID, List<DisbursementOutboxEvent>> outboxByTenant = new HashMap<>();

    @Override
    public synchronized Optional<LoanDisbursementAccountRecord> findLoan(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(loanId, "loanId is required");
        LoanDisbursementAccountRecord record = loans.get(loanId);
        if (record == null) {
            return Optional.empty();
        }
        if (!record.tenantId().equals(tenantId)) {
            throw new SecurityException("Tenant isolation violation for loan " + loanId);
        }
        return Optional.of(record);
    }

    @Override
    public synchronized void saveLoan(LoanDisbursementAccountRecord record) {
        Objects.requireNonNull(record, "record is required");
        loans.put(record.loanId(), record);
    }

    @Override
    public synchronized void saveLoanWithOptimisticLock(
            LoanDisbursementAccountRecord updatedRecord, long expectedVersion) {
        Objects.requireNonNull(updatedRecord, "updatedRecord is required");
        LoanDisbursementAccountRecord existing = loans.get(updatedRecord.loanId());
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
    public synchronized Optional<DisbursementIdempotencyRecord> findIdempotency(
            UUID tenantId, String idempotencyKey) {
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey is required");
        return Optional.ofNullable(idempotencyRecords.get(tenantId + ":" + idempotencyKey));
    }

    @Override
    public synchronized void saveIdempotency(DisbursementIdempotencyRecord record) {
        Objects.requireNonNull(record, "record is required");
        idempotencyRecords.put(record.tenantId() + ":" + record.idempotencyKey(), record);
    }

    @Override
    public synchronized void appendLedgerPostings(
            UUID tenantId, UUID loanId, List<DoubleEntryLedgerPosting> postings) {
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(loanId, "loanId is required");
        Objects.requireNonNull(postings, "postings is required");
        ledgerByTenantLoan
                .computeIfAbsent(tenantId + ":" + loanId, ignored -> new ArrayList<>())
                .addAll(postings);
    }

    @Override
    public synchronized List<DoubleEntryLedgerPosting> listLedgerPostings(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(loanId, "loanId is required");
        return List.copyOf(ledgerByTenantLoan.getOrDefault(tenantId + ":" + loanId, List.of()));
    }

    @Override
    public synchronized void appendOutbox(DisbursementOutboxEvent event) {
        Objects.requireNonNull(event, "event is required");
        outboxByTenant.computeIfAbsent(event.tenantId(), ignored -> new ArrayList<>()).add(event);
    }

    @Override
    public synchronized List<DisbursementOutboxEvent> listOutbox(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId is required");
        return List.copyOf(outboxByTenant.getOrDefault(tenantId, List.of()));
    }
}
