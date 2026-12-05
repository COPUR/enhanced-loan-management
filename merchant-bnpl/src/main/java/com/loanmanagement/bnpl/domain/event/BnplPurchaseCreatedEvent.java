package com.loanmanagement.bnpl.domain.event;

import com.loanmanagement.bnpl.domain.model.BnplFundingRail;

import java.time.Instant;

public record BnplPurchaseCreatedEvent(
        String eventId,
        Instant occurredOn,
        String purchaseId,
        String limitId,
        String orderId,
        String merchantId,
        long principalMinorUnits,
        String currency,
        int instalmentsCount,
        BnplFundingRail fundingRail
) implements BnplDomainEvent {

    @Override
    public String eventType() {
        return "evt.bnpl.purchase.created.v1";
    }

    @Override
    public String aggregateKey() {
        return purchaseId;
    }
}
