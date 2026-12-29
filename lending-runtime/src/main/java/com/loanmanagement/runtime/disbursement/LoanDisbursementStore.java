package com.loanmanagement.runtime.disbursement;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Tenant-isolated persistence port for loan disbursement state, idempotency records,
 * double-entry ledger journal postings, and transactional outbox events.
 */
public interface LoanDisbursementStore {

    Optional<DisbursementLoanRecord> findLoan(UUID tenantId, UUID loanId);

    boolean existsLoanInAnyTenant(UUID loanId);

    Optional<IdempotencyRecord> findIdempotencyRecord(UUID tenantId, String idempotencyKey);

    DisbursementLoanRecord commitDisbursementAtomically(
            DisbursementLoanRecord updatedLoan,
            long expectedVersion,
            IdempotencyRecord idempotencyRecord,
            List<LedgerJournalEntry> journalEntries,
            DisbursementOutboxEvent outboxEvent
    );

    List<LedgerJournalEntry> findJournalEntries(UUID tenantId, UUID loanId);

    List<DisbursementOutboxEvent> findOutboxEvents(UUID tenantId);
}
