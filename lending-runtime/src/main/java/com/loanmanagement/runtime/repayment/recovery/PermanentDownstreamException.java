package com.loanmanagement.runtime.repayment.recovery;

import java.util.Objects;

/**
 * Non-retryable permanent downstream rejection that must quarantine directly to dead-letter without retries.
 */
public class PermanentDownstreamException extends RuntimeException {

    private static final long serialVersionUID = 1L;
    private final String errorCode;

    public PermanentDownstreamException(String errorCode, String message) {
        super(Objects.requireNonNull(errorCode, "errorCode must not be null") + ": " + message);
        this.errorCode = errorCode;
    }

    public String errorCode() {
        return errorCode;
    }
}
