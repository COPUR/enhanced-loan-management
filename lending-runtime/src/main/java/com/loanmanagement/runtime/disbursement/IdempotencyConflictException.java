package com.loanmanagement.runtime.disbursement;

/**
 * Thrown when an idempotency key is reused with a different disbursement payload fingerprint.
 */
public class IdempotencyConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public IdempotencyConflictException(String message) {
        super(message);
    }
}
