package com.loanmanagement.runtime.disbursement.recovery;

import java.util.Objects;

/**
 * Non-retryable permanent failure raised by an outbound disbursement settlement rail.
 */
public class DisbursementPermanentDownstreamException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String errorCode;

    public DisbursementPermanentDownstreamException(String errorCode, String message) {
        super(Objects.requireNonNull(message, "message must not be null"));
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
    }

    public String errorCode() {
        return errorCode;
    }
}
