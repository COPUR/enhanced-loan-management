package com.loanmanagement.runtime.repayment.validation;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Fail-closed exception thrown when a raw loan repayment command violates one or more
 * syntactic, monetary, channel, role, temporal, or policy validation rules.
 */
public final class RepaymentInputValidationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient List<RepaymentValidationViolation> violations;

    public RepaymentInputValidationException(List<RepaymentValidationViolation> violations) {
        super(formatMessage(violations));
        this.violations = List.copyOf(Objects.requireNonNull(violations, "violations must not be null"));
    }

    public List<RepaymentValidationViolation> violations() {
        return violations;
    }

    public boolean hasCode(String code) {
        return violations.stream().anyMatch(v -> v.code().equals(code));
    }

    public List<String> violationCodes() {
        return violations.stream().map(RepaymentValidationViolation::code).toList();
    }

    private static String formatMessage(List<RepaymentValidationViolation> violations) {
        Objects.requireNonNull(violations, "violations must not be null");
        if (violations.isEmpty()) {
            throw new IllegalArgumentException("violations must not be empty");
        }
        return "Repayment input validation failed (" + violations.size() + " violation(s)): "
                + violations.stream()
                        .map(v -> v.field() + "[" + v.code() + "]: " + v.message())
                        .collect(Collectors.joining("; "));
    }
}
