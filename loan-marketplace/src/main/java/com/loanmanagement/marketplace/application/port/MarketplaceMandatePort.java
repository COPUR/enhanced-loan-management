package com.loanmanagement.marketplace.application.port;

public interface MarketplaceMandatePort {

    void verifyAllowed(String mandateId, String operation, long amountMinorUnits);
}
