package com.loanmanagement.runtime.repayment;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Single-domain persistence port for loan repayment schedules, idempotency keys, and outbox events.
 */
public interface LoanRepaymentScheduleStore {

    Optional<LoanRepaymentLedgerRecord> findLoan(UUID tenantId, UUID loanId);

    void saveLoan(LoanRepaymentLedgerRecord record);

    void saveLoanWithOptimisticLock(LoanRepaymentLedgerRecord updatedRecord, long expectedVersion);

    Optional<RepaymentIdempotencyRecord> findIdempotency(UUID tenantId, String idempotencyKey);

    void saveIdempotency(RepaymentIdempotencyRecord record);

    void appendOutbox(RepaymentOutboxEvent event);

    List<RepaymentOutboxEvent> listOutbox(UUID tenantId);
}
