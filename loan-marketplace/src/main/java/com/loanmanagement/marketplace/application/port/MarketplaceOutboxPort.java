package com.loanmanagement.marketplace.application.port;

public interface MarketplaceOutboxPort {

    void enqueue(MarketplaceOutboxMessage message);
}
