package com.loanmanagement.bnpl.application.port;

public interface BnplOutboxPort {

    void enqueue(BnplOutboxMessage message);
}
