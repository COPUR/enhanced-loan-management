package com.loanmanagement.dashboard.application.exception;

public class HumanConfirmationRequiredException extends RuntimeException {
    public HumanConfirmationRequiredException(String message) {
        super(message);
    }
}
