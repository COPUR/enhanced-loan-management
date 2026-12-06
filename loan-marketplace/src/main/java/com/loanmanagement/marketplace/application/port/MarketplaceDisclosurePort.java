package com.loanmanagement.marketplace.application.port;

public interface MarketplaceDisclosurePort {

    void verifyDisclosurePresent(
            String requestId,
            String offerId,
            String customerRef,
            String currency,
            long principalMinorUnits,
            int termMonths,
            int nominalAnnualRateBps);
}
