package com.loanmanagement.marketplace.application.exception;

public class HumanApprovalRequiredException extends RuntimeException {
    public HumanApprovalRequiredException(String message) {
        super(message);
    }
}
