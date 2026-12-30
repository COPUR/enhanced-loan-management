package com.loanmanagement.runtime.ratediscount;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Tenant-isolated persistence port for loan rate ledger state and transactional outbox events.
 */
public interface SalaryTransferRateDiscountStore {

    Optional<LoanRateLedgerRecord> findLoan(UUID tenantId, UUID loanId);

    boolean existsLoanInAnyTenant(UUID loanId);

    LoanRateLedgerRecord saveLoanAndOutboxAtomically(
            LoanRateLedgerRecord updatedLoan,
            long expectedVersion,
            RateDiscountOutboxEvent outboxEvent
    );

    List<RateDiscountOutboxEvent> findOutboxEvents(UUID tenantId);
}
