package com.loanmanagement.bnpl.application.exception;

public class BnplPurchaseNotFoundException extends RuntimeException {
    public BnplPurchaseNotFoundException(String message) {
        super(message);
    }
}
