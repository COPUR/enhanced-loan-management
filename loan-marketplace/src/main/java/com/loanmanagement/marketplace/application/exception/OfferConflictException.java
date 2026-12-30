package com.loanmanagement.marketplace.application.exception;

public class OfferConflictException extends RuntimeException {
    public OfferConflictException(String message) {
        super(message);
    }
}
