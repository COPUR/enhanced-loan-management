package com.loanmanagement.runtime.repayment.audittrail;

import java.util.Objects;

/**
 * Fail-closed exception thrown when an audit trail integrity or checkpoint sealing invariant
 * is violated.
 */
public class RepaymentAuditTrailIntegrityException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String reasonCode;

    public RepaymentAuditTrailIntegrityException(String reasonCode, String message) {
        super(Objects.requireNonNull(reasonCode, "reasonCode must not be null") + ": " + message);
        this.reasonCode = reasonCode;
    }

    public String reasonCode() {
        return reasonCode;
    }
}
