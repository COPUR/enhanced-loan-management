package com.loanmanagement.runtime.repayment;

/**
 * Fail-closed exception thrown when repayment allocation would cause overpayment,
 * negative balance drift, or principal schedule mismatch.
 */
public class RepaymentBalanceDriftException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public RepaymentBalanceDriftException(String message) {
        super(message);
    }
}
