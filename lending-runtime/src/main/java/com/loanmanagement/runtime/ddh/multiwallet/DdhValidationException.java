package com.loanmanagement.runtime.ddh.multiwallet;

/**
 * Thrown when malformed or out-of-policy input is supplied to Digital Dirham multi-wallet operations.
 */
public final class DdhValidationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String violationCode;

    public DdhValidationException(String violationCode, String message) {
        super(message);
        if (violationCode == null || violationCode.isBlank()) {
            throw new IllegalArgumentException("violationCode must not be blank");
        }
        this.violationCode = violationCode;
    }

    public String violationCode() {
        return violationCode;
    }
}
