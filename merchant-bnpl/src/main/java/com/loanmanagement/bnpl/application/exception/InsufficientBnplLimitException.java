package com.loanmanagement.bnpl.application.exception;

public class InsufficientBnplLimitException extends RuntimeException {
    public InsufficientBnplLimitException(String message) {
        super(message);
    }
}
