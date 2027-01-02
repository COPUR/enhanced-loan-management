package com.loanmanagement.runtime.repayment.idempotency;

/**
 * Raised when a repayment idempotency key is reused with a conflicting canonical payload fingerprint.
 */
public class RepaymentIdempotencyConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public RepaymentIdempotencyConflictException(String message) {
        super(message);
    }
}
