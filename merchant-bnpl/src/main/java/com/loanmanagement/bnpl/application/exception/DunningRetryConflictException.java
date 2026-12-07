package com.loanmanagement.bnpl.application.exception;

public class DunningRetryConflictException extends RuntimeException {
    public DunningRetryConflictException(String message) {
        super(message);
    }
}
