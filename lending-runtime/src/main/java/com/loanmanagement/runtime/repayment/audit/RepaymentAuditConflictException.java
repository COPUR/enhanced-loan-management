package com.loanmanagement.runtime.repayment.audit;

/**
 * Raised when a repayment idempotency key is reused with a conflicting payload or concurrent duplicate insert.
 */
public class RepaymentAuditConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public RepaymentAuditConflictException(String message) {
        super(message);
    }
}
