package com.loanmanagement.marketplace.domain.event;

import java.time.Instant;

public sealed interface MarketplaceDomainEvent permits
        LoanOfferReceivedEvent,
        LoanOfferExpiredEvent,
        LoanDisbursedEvent,
        WalletCreditedEvent,
        WalletCreditFailedEvent,
        LoanDisbursementCompensatedEvent {

    String eventId();

    String eventType();

    Instant occurredOn();

    String aggregateKey();
}
