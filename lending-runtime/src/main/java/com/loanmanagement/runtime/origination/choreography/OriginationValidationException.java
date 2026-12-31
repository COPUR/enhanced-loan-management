package com.loanmanagement.runtime.origination.choreography;

/**
 * Fail-closed validation exception for malformed or out-of-policy origination requests.
 */
public final class OriginationValidationException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final String errorCode;

    public OriginationValidationException(String errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public String errorCode() {
        return errorCode;
    }
}
