package com.loanmanagement.bnpl.application.exception;

public class BnplRuleViolationException extends RuntimeException {
    public BnplRuleViolationException(String message) {
        super(message);
    }
}
