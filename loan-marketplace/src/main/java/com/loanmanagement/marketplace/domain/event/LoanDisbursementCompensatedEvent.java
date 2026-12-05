package com.loanmanagement.marketplace.domain.event;

import java.time.Instant;

public record LoanDisbursementCompensatedEvent(
        String eventId,
        Instant occurredOn,
        String disbursementId,
        String requestId,
        String offerId,
        String bankCode,
        String walletId,
        String reasonCode,
        String compensationRef
) implements MarketplaceDomainEvent {

    @Override
    public String eventType() {
        return "evt.ln.loan.disbursement-compensated.v1";
    }

    @Override
    public String aggregateKey() {
        return requestId;
    }
}
