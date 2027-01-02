package com.loanmanagement.runtime.repayment.idempotency;

import java.util.Objects;

/**
 * Raised fail-closed when an idempotency key has expired past its retention window or exceeded its replay limit.
 */
public class RepaymentIdempotencyExpiredException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String errorCode;

    public RepaymentIdempotencyExpiredException(String errorCode, String detail) {
        super("[" + Objects.requireNonNull(errorCode, "errorCode must not be null") + "] "
                + Objects.requireNonNull(detail, "detail must not be null"));
        this.errorCode = errorCode;
    }

    public String errorCode() {
        return errorCode;
    }
}
