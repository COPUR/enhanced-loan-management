package com.loanmanagement.bnpl.domain.event;

import java.time.Instant;

public sealed interface BnplDomainEvent permits
        BnplLimitAssignedEvent,
        BnplPurchaseCreatedEvent,
        BnplInstalmentCollectedEvent,
        BnplInstalmentFailedEvent {

    String eventId();

    String eventType();

    Instant occurredOn();

    String aggregateKey();
}
