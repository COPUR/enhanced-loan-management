package com.loanmanagement.runtime.ddh.multiwallet;

/**
 * Thrown when a holder access rule refuses wallet opening or operation (disallowed holder type, missing KYC,
 * wallet-count cap exceeded, or feature kill-switch disabled).
 */
public final class DdhHolderAccessRestrictedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String reasonCode;

    public DdhHolderAccessRestrictedException(String reasonCode, String message) {
        super(message);
        if (reasonCode == null || reasonCode.isBlank()) {
            throw new IllegalArgumentException("reasonCode must not be blank");
        }
        this.reasonCode = reasonCode;
    }

    public String reasonCode() {
        return reasonCode;
    }
}
