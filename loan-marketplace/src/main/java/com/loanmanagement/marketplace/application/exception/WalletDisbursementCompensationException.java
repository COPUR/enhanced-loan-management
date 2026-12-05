package com.loanmanagement.marketplace.application.exception;

public class WalletDisbursementCompensationException extends RuntimeException {

    private final String disbursementId;
    private final String compensationRef;

    public WalletDisbursementCompensationException(String disbursementId, String compensationRef, String message) {
        super(message);
        this.disbursementId = disbursementId;
        this.compensationRef = compensationRef;
    }

    public String getDisbursementId() {
        return disbursementId;
    }

    public String getCompensationRef() {
        return compensationRef;
    }
}
