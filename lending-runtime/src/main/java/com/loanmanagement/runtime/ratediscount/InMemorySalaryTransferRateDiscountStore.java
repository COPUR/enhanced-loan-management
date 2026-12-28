package com.loanmanagement.runtime.ratediscount;

import jakarta.persistence.OptimisticLockException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe in-memory store mirroring PostgreSQL RLS composite tenant keys and @Version checks.
 */
public class InMemorySalaryTransferRateDiscountStore implements SalaryTransferRateDiscountStore {

    private final Map<String, LoanRateLedgerRecord> loansByTenantKey = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> loanOwnerTenant = new ConcurrentHashMap<>();
    private final Map<UUID, List<RateDiscountOutboxEvent>> outboxByTenant = new ConcurrentHashMap<>();

    public void seedLoan(LoanRateLedgerRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        loansByTenantKey.put(compositeKey(record.tenantId(), record.loanId()), record);
        loanOwnerTenant.put(record.loanId(), record.tenantId());
    }

    @Override
    public Optional<LoanRateLedgerRecord> findLoan(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        return Optional.ofNullable(loansByTenantKey.get(compositeKey(tenantId, loanId)));
    }

    @Override
    public boolean existsLoanInAnyTenant(UUID loanId) {
        Objects.requireNonNull(loanId, "loanId must not be null");
        return loanOwnerTenant.containsKey(loanId);
    }

    @Override
    public synchronized LoanRateLedgerRecord saveLoanAndOutboxAtomically(
            LoanRateLedgerRecord updatedLoan,
            long expectedVersion,
            RateDiscountOutboxEvent outboxEvent
    ) {
        Objects.requireNonNull(updatedLoan, "updatedLoan must not be null");
        Objects.requireNonNull(outboxEvent, "outboxEvent must not be null");

        String key = compositeKey(updatedLoan.tenantId(), updatedLoan.loanId());
        LoanRateLedgerRecord existing = loansByTenantKey.get(key);
        if (existing == null) {
            throw new SecurityException("Loan not accessible in tenant scope");
        }
        if (existing.version() != expectedVersion) {
            throw new OptimisticLockException(
                    "Stale loan version: expected " + expectedVersion + " but found " + existing.version()
            );
        }

        loansByTenantKey.put(key, updatedLoan);
        outboxByTenant
                .computeIfAbsent(updatedLoan.tenantId(), ignored -> new ArrayList<>())
                .add(outboxEvent);
        return updatedLoan;
    }

    @Override
    public List<RateDiscountOutboxEvent> findOutboxEvents(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        List<RateDiscountOutboxEvent> events = outboxByTenant.get(tenantId);
        if (events == null) {
            return List.of();
        }
        return Collections.unmodifiableList(new ArrayList<>(events));
    }

    private static String compositeKey(UUID tenantId, UUID loanId) {
        return tenantId + ":" + loanId;
    }
}
