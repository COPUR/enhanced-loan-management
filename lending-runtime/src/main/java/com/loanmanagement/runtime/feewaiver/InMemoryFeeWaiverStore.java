package com.loanmanagement.runtime.feewaiver;

import jakarta.persistence.OptimisticLockException;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class InMemoryFeeWaiverStore implements FeeWaiverStore {

    private final Map<String, FeeLedgerRecord> ledgers = new ConcurrentHashMap<>();
    private final List<FeeWaiverOutboxEvent> outbox = new ArrayList<>();

    public FeeLedgerRecord seedFeeLedger(
            UUID tenantId, String loanId, BigDecimal outstandingFee, BigDecimal tenantWaiverPolicyLimit) {
        FeeLedgerRecord rec = new FeeLedgerRecord(tenantId, loanId, outstandingFee, tenantWaiverPolicyLimit, 1L);
        ledgers.put(loanId, rec);
        return rec;
    }

    @Override
    public Optional<FeeLedgerRecord> findByTenantAndLoanId(UUID tenantId, String loanId) {
        FeeLedgerRecord rec = ledgers.get(loanId);
        if (rec == null || !rec.tenantId().equals(tenantId)) {
            return Optional.empty();
        }
        return Optional.of(rec);
    }

    @Override
    public boolean existsForAnyTenant(String loanId) {
        return ledgers.containsKey(loanId);
    }

    @Override
    public synchronized FeeLedgerRecord saveFeeLedgerAndOutboxAtomically(
            FeeLedgerRecord updatedLedger,
            long expectedVersion,
            FeeWaiverOutboxEvent outboxEvent) {
        FeeLedgerRecord existing = ledgers.get(updatedLedger.loanId());
        if (existing == null || !existing.tenantId().equals(updatedLedger.tenantId())) {
            throw new SecurityException("Tenant isolation violation for loan " + updatedLedger.loanId());
        }
        if (existing.version() != expectedVersion) {
            throw new OptimisticLockException(
                    "Stale version " + expectedVersion + " for loan " + updatedLedger.loanId());
        }
        ledgers.put(updatedLedger.loanId(), updatedLedger);
        outbox.add(outboxEvent);
        return updatedLedger;
    }

    @Override
    public synchronized List<FeeWaiverOutboxEvent> outboxEventsForTenant(UUID tenantId) {
        return outbox.stream().filter(e -> e.tenantId().equals(tenantId)).toList();
    }
}
