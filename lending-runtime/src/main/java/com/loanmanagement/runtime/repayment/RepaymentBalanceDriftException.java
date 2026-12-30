package com.loanmanagement.runtime.repayment;

import java.util.Objects;

/**
 * Fail-closed domain exception raised when repayment allocation detects balance drift,
 * overpayment, negative remaining principal, closed loan state, or idempotency payload conflict.
 */
public final class RepaymentBalanceDriftException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String reasonCode;

    public RepaymentBalanceDriftException(String reasonCode, String message) {
        super(Objects.requireNonNull(message, "message is required"));
        if (reasonCode == null || reasonCode.isBlank()) {
            throw new IllegalArgumentException("reasonCode must be non-blank");
        }
        this.reasonCode = reasonCode;
    }

    public String reasonCode() {
        return reasonCode;
    }
}
