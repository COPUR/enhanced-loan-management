package com.loanmanagement.bnpl.application.port;

public interface BnplOutboxPort {

    void enqueue(BnplOutboxMessage message);

    /**
     * Relays staged outbox messages after state and idempotency records are persisted.
     */
    default void relayPending() {
    }
}
