package com.loanmanagement.runtime.feewaiver;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface FeeWaiverStore {

    Optional<FeeLedgerRecord> findByTenantAndLoanId(UUID tenantId, String loanId);

    boolean existsForAnyTenant(String loanId);

    FeeLedgerRecord saveFeeLedgerAndOutboxAtomically(
            FeeLedgerRecord updatedLedger,
            long expectedVersion,
            FeeWaiverOutboxEvent outboxEvent);

    List<FeeWaiverOutboxEvent> outboxEventsForTenant(UUID tenantId);
}
