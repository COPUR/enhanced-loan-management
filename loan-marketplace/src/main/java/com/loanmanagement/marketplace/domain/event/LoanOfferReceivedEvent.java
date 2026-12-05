package com.loanmanagement.marketplace.domain.event;

import java.time.Instant;

public record LoanOfferReceivedEvent(
        String eventId,
        Instant occurredOn,
        String requestId,
        String offerId,
        String bankCode,
        long principalMinorUnits,
        int effectiveAnnualAprBps,
        Instant expiresAtUtc
) implements MarketplaceDomainEvent {

    @Override
    public String eventType() {
        return "evt.ln.offer.received.v1";
    }

    @Override
    public String aggregateKey() {
        return requestId;
    }
}
