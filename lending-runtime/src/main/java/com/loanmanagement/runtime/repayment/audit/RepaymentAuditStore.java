package com.loanmanagement.runtime.repayment.audit;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence port for single-domain tenant-scoped loan repayment schedule reconciliation and audit trail storage.
 */
public interface RepaymentAuditStore {

    Optional<RepaymentAuditLedgerState> findLoan(UUID tenantId, UUID loanId);

    boolean existsLoanInAnyTenant(UUID loanId);

    Optional<StoredRepaymentAuditIdempotency> findIdempotency(UUID tenantId, String idempotencyKey);

    RepaymentAuditLedgerState commitAuditedTransitionAtomically(
            RepaymentAuditLedgerState updatedState,
            long expectedVersion,
            StoredRepaymentAuditIdempotency idempotencyToStoreOrNull,
            RepaymentAuditEntry auditEntry,
            RepaymentAuditOutboxEvent outboxEvent
    );

    List<RepaymentAuditEntry> findAuditTrail(UUID tenantId, UUID loanId);

    List<RepaymentAuditOutboxEvent> findOutboxEvents(UUID tenantId);
}
