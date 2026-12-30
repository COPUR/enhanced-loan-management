package com.loanmanagement.runtime.disbursement;

import java.util.Objects;

/**
 * Fail-closed domain exception raised when disbursement idempotency, approval state,
 * principal amount, borrower account, or double-entry ledger reconciliation checks fail.
 */
public final class DisbursementGuardException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String reasonCode;

    public DisbursementGuardException(String reasonCode, String message) {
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
