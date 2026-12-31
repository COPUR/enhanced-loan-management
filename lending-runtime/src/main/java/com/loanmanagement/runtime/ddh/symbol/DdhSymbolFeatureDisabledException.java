package com.loanmanagement.runtime.ddh.symbol;

/**
 * Raised when the ELMS-71 Dirham symbol kill switch is disabled or access is restricted.
 */
public final class DdhSymbolFeatureDisabledException extends RuntimeException {

    private static final long serialVersionUID = 1L;
    private final String reasonCode;

    public DdhSymbolFeatureDisabledException(String reasonCode, String message) {
        super(message);
        if (reasonCode == null || reasonCode.isBlank()) {
            throw new IllegalArgumentException("reasonCode must not be blank");
        }
        this.reasonCode = reasonCode.trim();
    }

    public String reasonCode() {
        return reasonCode;
    }
}
