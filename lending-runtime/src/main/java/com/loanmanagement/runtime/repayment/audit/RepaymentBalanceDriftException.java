package com.loanmanagement.runtime.repayment.audit;

import java.util.Objects;

/**
 * Raised when a repayment would cause an overpayment, negative balance, or principal-interest schedule drift.
 */
public class RepaymentBalanceDriftException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String errorCode;

    public RepaymentBalanceDriftException(String errorCode, String detail) {
        super("[" + Objects.requireNonNull(errorCode, "errorCode must not be null") + "] "
                + Objects.requireNonNull(detail, "detail must not be null"));
        this.errorCode = errorCode;
    }

    public String errorCode() {
        return errorCode;
    }
}
