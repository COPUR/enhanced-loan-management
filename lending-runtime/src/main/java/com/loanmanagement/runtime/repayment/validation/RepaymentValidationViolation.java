package com.loanmanagement.runtime.repayment.validation;

import java.util.Objects;

/**
 * Structured single-field validation violation for a loan repayment reconciliation command.
 */
public record RepaymentValidationViolation(
        String field,
        String code,
        String message
) {
    public RepaymentValidationViolation {
        if (field == null || field.isBlank()) {
            throw new IllegalArgumentException("field must not be blank");
        }
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("code must not be blank");
        }
        Objects.requireNonNull(message, "message must not be null");
        if (message.isBlank()) {
            throw new IllegalArgumentException("message must not be blank");
        }
    }
}
