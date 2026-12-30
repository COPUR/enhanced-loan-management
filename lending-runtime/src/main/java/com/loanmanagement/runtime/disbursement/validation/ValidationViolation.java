package com.loanmanagement.runtime.disbursement.validation;

import java.util.Objects;

/**
 * Immutable field-level validation violation returned fail-closed before any ledger mutation.
 */
public record ValidationViolation(
        String field,
        String code,
        String message
) {
    public ValidationViolation {
        if (field == null || field.isBlank()) {
            throw new IllegalArgumentException("field must not be blank");
        }
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("code must not be blank");
        }
        if (message == null || message.isBlank()) {
            throw new IllegalArgumentException("message must not be blank");
        }
        Objects.requireNonNull(field);
    }
}
