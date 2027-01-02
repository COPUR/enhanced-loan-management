package com.loanmanagement.runtime.repayment.audittrail;

import java.util.List;
import java.util.UUID;

/**
 * Persistence port for ELMS-200 repayment reconciliation audit trail records, checkpoints,
 * and transactional outbox events.
 */
public interface RepaymentAuditTrailStore {

    List<RepaymentAuditTrailRecord> findTrailRecords(UUID tenantId, UUID loanId);

    List<RepaymentAuditCheckpoint> findCheckpoints(UUID tenantId, UUID loanId);

    List<RepaymentAuditTrailOutboxEvent> findOutboxEvents(UUID tenantId);

    boolean existsTrailInAnyTenant(UUID loanId);

    void appendTrailRecordAtomically(
            RepaymentAuditTrailRecord record,
            RepaymentAuditTrailOutboxEvent outboxEvent
    );

    void sealCheckpointAtomically(
            RepaymentAuditCheckpoint checkpoint,
            RepaymentAuditTrailRecord sealRecord,
            RepaymentAuditTrailOutboxEvent outboxEvent
    );
}
