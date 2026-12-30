package com.loanmanagement.runtime.disbursement;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Single-domain persistence port for loan disbursements, double-entry postings, idempotency, and outbox.
 */
public interface LoanDisbursementStore {

    Optional<LoanDisbursementAccountRecord> findLoan(UUID tenantId, UUID loanId);

    void saveLoan(LoanDisbursementAccountRecord record);

    void saveLoanWithOptimisticLock(LoanDisbursementAccountRecord updatedRecord, long expectedVersion);

    Optional<DisbursementIdempotencyRecord> findIdempotency(UUID tenantId, String idempotencyKey);

    void saveIdempotency(DisbursementIdempotencyRecord record);

    void appendLedgerPostings(UUID tenantId, UUID loanId, List<DoubleEntryLedgerPosting> postings);

    List<DoubleEntryLedgerPosting> listLedgerPostings(UUID tenantId, UUID loanId);

    void appendOutbox(DisbursementOutboxEvent event);

    List<DisbursementOutboxEvent> listOutbox(UUID tenantId);
}
