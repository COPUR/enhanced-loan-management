package com.loanmanagement.bnpl.domain.event;

import com.loanmanagement.bnpl.domain.model.BnplFundingRail;

import java.time.Instant;

public record BnplInstalmentCollectedEvent(
        String eventId,
        Instant occurredOn,
        String purchaseId,
        String limitId,
        int instalmentNumber,
        long amountMinorUnits,
        String currency,
        BnplFundingRail fundingRail,
        String collectionRef
) implements BnplDomainEvent {

    @Override
    public String eventType() {
        return "evt.bnpl.instalment.collected.v1";
    }

    @Override
    public String aggregateKey() {
        return purchaseId;
    }
}
