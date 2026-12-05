package com.loanmanagement.bnpl.application.exception;

public class BnplLimitNotFoundException extends RuntimeException {
    public BnplLimitNotFoundException(String message) {
        super(message);
    }
}
