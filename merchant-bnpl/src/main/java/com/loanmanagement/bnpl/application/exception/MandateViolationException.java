package com.loanmanagement.bnpl.application.exception;

public class MandateViolationException extends RuntimeException {
    public MandateViolationException(String message) {
        super(message);
    }
}
