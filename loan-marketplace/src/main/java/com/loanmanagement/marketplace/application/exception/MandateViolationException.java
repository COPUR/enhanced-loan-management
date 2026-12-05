package com.loanmanagement.marketplace.application.exception;

public class MandateViolationException extends RuntimeException {
    public MandateViolationException(String message) {
        super(message);
    }
}
