package com.loanmanagement.runtime.repayment.validation;

import java.util.Objects;

/**
 * Structured, non-leaking input validation violation for a loan repayment command field.
 */
public record RepaymentValidationViolation(
        String field,
        String code,
        String message
) {
    public RepaymentValidationViolation {
        Objects.requireNonNull(field, "field must not be null");
        Objects.requireNonNull(code, "code must not be null");
        Objects.requireNonNull(message, "message must not be null");
        if (field.isBlank() || code.isBlank() || message.isBlank()) {
            throw new IllegalArgumentException("field, code, and message must not be blank");
        }
    }
}
