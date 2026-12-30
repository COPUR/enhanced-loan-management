package com.loanmanagement.runtime.disbursement.audit;

/**
 * Raised when a tenant-scoped idempotency key is reused with a conflicting payload fingerprint.
 */
public class DisbursementAuditConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public DisbursementAuditConflictException(String message) {
        super(message);
    }
}
