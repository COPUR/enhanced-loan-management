package com.loanmanagement.runtime.disbursement.audit;

/**
 * Auditable state transitions recorded in the loan disbursement audit trail.
 */
public enum AuditTransitionType {
    DISBURSEMENT_EXECUTED,
    DISBURSEMENT_REPLAYED,
    IDEMPOTENCY_CONFLICT_REJECTED,
    POLICY_VIOLATION_REJECTED,
    RECONCILIATION_VERIFIED,
    RECONCILIATION_DRIFT_DETECTED
}
