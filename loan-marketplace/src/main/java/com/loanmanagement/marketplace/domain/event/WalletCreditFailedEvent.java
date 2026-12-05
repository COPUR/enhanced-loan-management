package com.loanmanagement.marketplace.domain.event;

import java.time.Instant;

public record WalletCreditFailedEvent(
        String eventId,
        Instant occurredOn,
        String disbursementId,
        String requestId,
        String offerId,
        String bankCode,
        String walletId,
        String reasonCode
) implements MarketplaceDomainEvent {

    @Override
    public String eventType() {
        return "wallet.credit.failed.v1";
    }

    @Override
    public String aggregateKey() {
        return walletId;
    }
}
