package com.loanmanagement.runtime.ddh.symbol;

/**
 * Raised when an idempotency key is reused with a conflicting statement command payload.
 */
public final class DdhSymbolIdempotencyConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public DdhSymbolIdempotencyConflictException(String message) {
        super(message);
    }
}
