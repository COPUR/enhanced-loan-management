package com.loanmanagement.runtime.repayment.validation;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Fail-closed domain exception carrying structured repayment input validation violations
 * without leaking internal state or sensitive payloads.
 */
public class RepaymentInputValidationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient List<RepaymentValidationViolation> violations;

    public RepaymentInputValidationException(List<RepaymentValidationViolation> violations) {
        super(formatMessage(violations));
        this.violations = List.copyOf(violations);
    }

    public List<RepaymentValidationViolation> violations() {
        return violations;
    }

    public boolean hasCode(String code) {
        Objects.requireNonNull(code, "code must not be null");
        return violations.stream().anyMatch(v -> code.equals(v.code()));
    }

    private static String formatMessage(List<RepaymentValidationViolation> violations) {
        if (violations == null || violations.isEmpty()) {
            throw new IllegalArgumentException("violations must not be null or empty");
        }
        String summary = violations.stream()
                .map(v -> v.field() + ":" + v.code())
                .collect(Collectors.joining(", "));
        return "Repayment input validation failed (" + violations.size() + " violation(s)): " + summary;
    }
}
