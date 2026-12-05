package com.loanmanagement.marketplace.domain.event;

import java.time.Instant;

public record LoanOfferExpiredEvent(
        String eventId,
        Instant occurredOn,
        String requestId,
        String offerId,
        String bankCode,
        Instant expiredAtUtc
) implements MarketplaceDomainEvent {

    @Override
    public String eventType() {
        return "evt.ln.offer.expired.v1";
    }

    @Override
    public String aggregateKey() {
        return requestId;
    }
}
