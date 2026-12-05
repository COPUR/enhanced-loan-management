package com.loanmanagement.dashboard.application.exception;

public class DashboardIdempotencyConflictException extends RuntimeException {
    public DashboardIdempotencyConflictException(String message) {
        super(message);
    }
}
