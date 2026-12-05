package com.loanmanagement.dashboard.application.exception;

public class OfferAlreadyDecidedException extends RuntimeException {
    public OfferAlreadyDecidedException(String message) {
        super(message);
    }
}
