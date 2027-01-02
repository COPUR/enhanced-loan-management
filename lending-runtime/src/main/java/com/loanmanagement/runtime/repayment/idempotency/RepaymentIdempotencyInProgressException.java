package com.loanmanagement.runtime.repayment.idempotency;

/**
 * Raised fail-closed when a duplicate request arrives while an active IN_PROGRESS claim lease is still valid.
 */
public class RepaymentIdempotencyInProgressException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public RepaymentIdempotencyInProgressException(String message) {
        super(message);
    }
}
