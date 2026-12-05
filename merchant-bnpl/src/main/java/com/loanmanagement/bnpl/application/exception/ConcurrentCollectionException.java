package com.loanmanagement.bnpl.application.exception;

public class ConcurrentCollectionException extends RuntimeException {
    public ConcurrentCollectionException(String message) {
        super(message);
    }
}
