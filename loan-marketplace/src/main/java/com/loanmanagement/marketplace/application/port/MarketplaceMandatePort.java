package com.loanmanagement.marketplace.application.port;

public interface MarketplaceMandatePort {

    void verifyAllowed(String mandateId, String operation, long amountMinorUnits);

    default void releaseSpend(String mandateId, String operation, long amountMinorUnits) {
        // Optional compensation hook for adapters tracking stateful spend caps.
    }
}
