package com.loanmanagement.bnpl.domain.event;

import java.time.Instant;

public record BnplLimitAssignedEvent(
        String eventId,
        Instant occurredOn,
        String limitId,
        String customerRef,
        String merchantId,
        long approvedLimitMinorUnits,
        String currency,
        int maxInstalments
) implements BnplDomainEvent {

    @Override
    public String eventType() {
        return "evt.bnpl.limit.assigned.v1";
    }

    @Override
    public String aggregateKey() {
        return limitId;
    }
}
