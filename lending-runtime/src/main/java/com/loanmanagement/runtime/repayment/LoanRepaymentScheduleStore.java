package com.loanmanagement.runtime.repayment;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Tenant-isolated persistence port for loan repayment schedule, idempotency records,
 * and transactional outbox events.
 */
public interface LoanRepaymentScheduleStore {

    Optional<LoanRepaymentLedgerRecord> findLoan(UUID tenantId, UUID loanId);

    boolean existsLoanInAnyTenant(UUID loanId);

    Optional<RepaymentIdempotencyRecord> findIdempotencyRecord(UUID tenantId, String idempotencyKey);

    LoanRepaymentLedgerRecord commitRepaymentAtomically(
            LoanRepaymentLedgerRecord updatedLoan,
            long expectedVersion,
            RepaymentIdempotencyRecord idempotencyRecord,
            RepaymentOutboxEvent outboxEvent
    );

    List<RepaymentOutboxEvent> findOutboxEvents(UUID tenantId);
}
