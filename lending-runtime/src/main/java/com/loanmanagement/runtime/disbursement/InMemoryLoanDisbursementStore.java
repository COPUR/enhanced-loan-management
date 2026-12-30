package com.loanmanagement.runtime.disbursement;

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
public class InMemoryLoanDisbursementStore implements LoanDisbursementStore {

    private final Map<String, DisbursementLoanRecord> loansByTenantKey = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> loanOwnerTenant = new ConcurrentHashMap<>();
    private final Map<String, IdempotencyRecord> idempotencyByTenantKey = new ConcurrentHashMap<>();
    private final Map<String, List<LedgerJournalEntry>> journalByTenantLoan = new ConcurrentHashMap<>();
    private final Map<UUID, List<DisbursementOutboxEvent>> outboxByTenant = new ConcurrentHashMap<>();

    public void seedLoan(DisbursementLoanRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        loansByTenantKey.put(compositeKey(record.tenantId(), record.loanId()), record);
        loanOwnerTenant.put(record.loanId(), record.tenantId());
    }

    public void seedJournalEntry(LedgerJournalEntry entry) {
        Objects.requireNonNull(entry, "entry must not be null");
        journalByTenantLoan
                .computeIfAbsent(compositeKey(entry.tenantId(), entry.loanId()), ignored -> new ArrayList<>())
                .add(entry);
    }

    @Override
    public Optional<DisbursementLoanRecord> findLoan(UUID tenantId, UUID loanId) {
        return Optional.ofNullable(loansByTenantKey.get(compositeKey(tenantId, loanId)));
    }

    @Override
    public boolean existsLoanInAnyTenant(UUID loanId) {
        return loanOwnerTenant.containsKey(loanId);
    }

    @Override
    public Optional<IdempotencyRecord> findIdempotencyRecord(UUID tenantId, String idempotencyKey) {
        return Optional.ofNullable(idempotencyByTenantKey.get(tenantId + ":" + idempotencyKey));
    }

    @Override
    public synchronized DisbursementLoanRecord commitDisbursementAtomically(
            DisbursementLoanRecord updatedLoan,
            long expectedVersion,
            IdempotencyRecord idempotencyRecord,
            List<LedgerJournalEntry> journalEntries,
            DisbursementOutboxEvent outboxEvent
    ) {
        String loanKey = compositeKey(updatedLoan.tenantId(), updatedLoan.loanId());
        DisbursementLoanRecord existing = loansByTenantKey.get(loanKey);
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
            throw new IdempotencyConflictException(
                    "Concurrent duplicate idempotency key: " + idempotencyRecord.idempotencyKey()
            );
        }

        loansByTenantKey.put(loanKey, updatedLoan);
        idempotencyByTenantKey.put(idemKey, idempotencyRecord);
        journalByTenantLoan
                .computeIfAbsent(loanKey, ignored -> new ArrayList<>())
                .addAll(journalEntries);
        outboxByTenant
                .computeIfAbsent(updatedLoan.tenantId(), ignored -> new ArrayList<>())
                .add(outboxEvent);
        return updatedLoan;
    }

    @Override
    public List<LedgerJournalEntry> findJournalEntries(UUID tenantId, UUID loanId) {
        List<LedgerJournalEntry> entries = journalByTenantLoan.get(compositeKey(tenantId, loanId));
        return entries == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(entries));
    }

    @Override
    public List<DisbursementOutboxEvent> findOutboxEvents(UUID tenantId) {
        List<DisbursementOutboxEvent> events = outboxByTenant.get(tenantId);
        return events == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(events));
    }

    private static String compositeKey(UUID tenantId, UUID loanId) {
        return tenantId + ":" + loanId;
    }
}
