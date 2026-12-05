package com.loanmanagement.bnpl.domain.event;

import com.loanmanagement.bnpl.domain.model.BnplFundingRail;

import java.time.Instant;

public record BnplInstalmentFailedEvent(
        String eventId,
        Instant occurredOn,
        String purchaseId,
        String limitId,
        int instalmentNumber,
        long amountMinorUnits,
        String currency,
        BnplFundingRail fundingRail,
        String reasonCode,
        int retryAttempt,
        Instant nextRetryAtUtc
) implements BnplDomainEvent {

    @Override
    public String eventType() {
        return "evt.bnpl.instalment.failed.v1";
    }

    @Override
    public String aggregateKey() {
        return purchaseId;
    }
}
