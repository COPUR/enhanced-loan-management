package com.loanmanagement.runtime.origination.choreography;

/**
 * Fail-closed conflict exception when an idempotency key is reused with a different payload.
 */
public final class OriginationChoreographyConflictException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final String errorCode;

    public OriginationChoreographyConflictException(String errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public String errorCode() {
        return errorCode;
    }
}
