package com.loanmanagement.runtime.repayment.concurrency;

/**
 * Thrown when per-loan concurrency lock acquisition exceeds the configured timeout.
 */
public class RepaymentConcurrencyLockTimeoutException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public RepaymentConcurrencyLockTimeoutException(String message) {
        super(message);
    }

    public RepaymentConcurrencyLockTimeoutException(String message, Throwable cause) {
        super(message, cause);
    }
}
