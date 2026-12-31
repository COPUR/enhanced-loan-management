package com.loanmanagement.runtime.ddh.multiwallet;

/**
 * Thrown when an idempotency key is replayed with a different command fingerprint.
 */
public final class DdhIdempotencyConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public DdhIdempotencyConflictException(String message) {
        super(message);
    }
}
