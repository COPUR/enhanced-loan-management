package com.loanmanagement.runtime.repayment.recovery;

import java.util.Objects;

/**
 * Retryable transient failure raised by a downstream clearing or accounting participant.
 */
public class TransientDownstreamException extends RuntimeException {

    private static final long serialVersionUID = 1L;
    private final String errorCode;

    public TransientDownstreamException(String errorCode, String message) {
        super(Objects.requireNonNull(errorCode, "errorCode must not be null") + ": " + message);
        this.errorCode = errorCode;
    }

    public String errorCode() {
        return errorCode;
    }
}
