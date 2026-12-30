package com.loanmanagement.runtime.disbursement.audit;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Tenant-isolated persistence port for loan disbursement audit trail, idempotency records,
 * optimistic locking, and transactional outbox events.
 */
public interface DisbursementAuditStore {

    Optional<DisbursementAuditLedgerState> findLoan(UUID tenantId, UUID loanId);

    boolean existsLoanInAnyTenant(UUID loanId);

    Optional<StoredAuditIdempotency> findIdempotency(UUID tenantId, String idempotencyKey);

    DisbursementAuditLedgerState commitAuditedTransitionAtomically(
            DisbursementAuditLedgerState updatedState,
            long expectedVersion,
            StoredAuditIdempotency idempotencyToStoreOrNull,
            DisbursementAuditEntry auditEntry,
            DisbursementAuditOutboxEvent outboxEvent
    );

    List<DisbursementAuditEntry> findAuditTrail(UUID tenantId, UUID loanId);

    List<DisbursementAuditOutboxEvent> findOutboxEvents(UUID tenantId);
}
