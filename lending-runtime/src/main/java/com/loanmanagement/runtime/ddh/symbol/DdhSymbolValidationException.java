package com.loanmanagement.runtime.ddh.symbol;

/**
 * Fail-closed domain validation exception for ELMS-71 Dirham symbol and statement guards.
 */
public final class DdhSymbolValidationException extends RuntimeException {

    private static final long serialVersionUID = 1L;
    private final String violationCode;

    public DdhSymbolValidationException(String violationCode, String message) {
        super(message);
        if (violationCode == null || violationCode.isBlank()) {
            throw new IllegalArgumentException("violationCode must not be blank");
        }
        this.violationCode = violationCode.trim();
    }

    public String violationCode() {
        return violationCode;
    }
}
