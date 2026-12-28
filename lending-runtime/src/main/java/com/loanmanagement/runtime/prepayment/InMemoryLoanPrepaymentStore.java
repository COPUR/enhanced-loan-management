package com.loanmanagement.runtime.prepayment;

import jakarta.persistence.OptimisticLockException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class InMemoryLoanPrepaymentStore implements LoanPrepaymentStore {

    private final Map<String, LoanScheduleRecord> loansById = new ConcurrentHashMap<>();
    private final List<PrepaymentOutboxEvent> outbox = new ArrayList<>();

    public LoanScheduleRecord seedLoan(
            UUID tenantId,
            String loanId,
            BigDecimal remainingPrincipal,
            BigDecimal annualInterestRate,
            int remainingInstalments,
            LocalDate nextDueDate) {
        LoanScheduleRecord rec = new LoanScheduleRecord(
                tenantId, loanId, remainingPrincipal, annualInterestRate,
                remainingInstalments, nextDueDate, 1L, List.of());
        loansById.put(loanId, rec);
        return rec;
    }

    @Override
    public Optional<LoanScheduleRecord> findByTenantAndLoanId(UUID tenantId, String loanId) {
        LoanScheduleRecord rec = loansById.get(loanId);
        if (rec == null || !rec.tenantId().equals(tenantId)) {
            return Optional.empty();
        }
        return Optional.of(rec);
    }

    @Override
    public boolean existsForAnyTenant(String loanId) {
        return loansById.containsKey(loanId);
    }

    @Override
    public synchronized LoanScheduleRecord saveScheduleAndOutboxAtomically(
            LoanScheduleRecord updatedSchedule,
            long expectedVersion,
            PrepaymentOutboxEvent outboxEvent) {
        LoanScheduleRecord existing = loansById.get(updatedSchedule.loanId());
        if (existing == null || !existing.tenantId().equals(updatedSchedule.tenantId())) {
            throw new SecurityException("Tenant isolation violation for loan " + updatedSchedule.loanId());
        }
        if (existing.version() != expectedVersion) {
            throw new OptimisticLockException(
                    "Stale version " + expectedVersion + " for loan " + updatedSchedule.loanId());
        }
        loansById.put(updatedSchedule.loanId(), updatedSchedule);
        outbox.add(outboxEvent);
        return updatedSchedule;
    }

    @Override
    public synchronized List<PrepaymentOutboxEvent> outboxEventsForTenant(UUID tenantId) {
        return outbox.stream().filter(e -> e.tenantId().equals(tenantId)).toList();
    }
}
