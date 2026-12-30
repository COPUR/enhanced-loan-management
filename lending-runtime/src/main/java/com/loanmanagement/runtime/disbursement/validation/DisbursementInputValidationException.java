package com.loanmanagement.runtime.disbursement.validation;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Fail-closed domain exception carrying structured input validation violations
 * without leaking internal state or sensitive payloads.
 */
public class DisbursementInputValidationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient List<ValidationViolation> violations;

    public DisbursementInputValidationException(List<ValidationViolation> violations) {
        super(formatMessage(violations));
        this.violations = List.copyOf(violations);
    }

    public List<ValidationViolation> violations() {
        return violations;
    }

    public boolean hasCode(String code) {
        Objects.requireNonNull(code, "code must not be null");
        return violations.stream().anyMatch(v -> code.equals(v.code()));
    }

    private static String formatMessage(List<ValidationViolation> violations) {
        if (violations == null || violations.isEmpty()) {
            throw new IllegalArgumentException("violations must not be null or empty");
        }
        String summary = violations.stream()
                .map(v -> v.field() + ":" + v.code())
                .collect(Collectors.joining(", "));
        return "Disbursement input validation failed (" + violations.size() + " violation(s)): " + summary;
    }
}
