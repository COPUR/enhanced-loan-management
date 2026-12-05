package com.loanmanagement.marketplace.domain.event;

import java.time.Instant;

public record LoanDisbursedEvent(
        String eventId,
        Instant occurredOn,
        String disbursementId,
        String requestId,
        String offerId,
        String bankCode,
        String walletId,
        long amountMinorUnits,
        String currency
) implements MarketplaceDomainEvent {

    @Override
    public String eventType() {
        return "evt.ln.loan.disbursed.v1";
    }

    @Override
    public String aggregateKey() {
        return requestId;
    }
}
