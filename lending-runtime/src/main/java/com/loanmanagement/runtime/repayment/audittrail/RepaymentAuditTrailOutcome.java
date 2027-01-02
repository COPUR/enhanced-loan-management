package com.loanmanagement.runtime.repayment.audittrail;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditReceipt;

import java.util.Objects;
import java.util.UUID;

/**
 * Atomic outcome returned by {@link RepaymentReconciliationAuditTrailGuardService#executeAndRecordAuditTrail}.
 */
public record RepaymentAuditTrailOutcome(
        UUID tenantId,
        UUID loanId,
        boolean replayed,
        RepaymentAuditReceipt repaymentReceipt,
        RepaymentAuditTrailRecord trailRecord,
        RepaymentAuditTrailOutboxEvent outboxEvent
) {

    public RepaymentAuditTrailOutcome {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(repaymentReceipt, "repaymentReceipt must not be null");
        Objects.requireNonNull(trailRecord, "trailRecord must not be null");
        Objects.requireNonNull(outboxEvent, "outboxEvent must not be null");
    }
}
