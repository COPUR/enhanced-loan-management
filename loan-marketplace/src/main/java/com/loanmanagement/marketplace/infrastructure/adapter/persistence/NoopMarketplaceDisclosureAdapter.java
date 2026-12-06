package com.loanmanagement.marketplace.infrastructure.adapter.persistence;

import com.loanmanagement.marketplace.application.port.MarketplaceDisclosurePort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnMissingBean(MarketplaceDisclosurePort.class)
public class NoopMarketplaceDisclosureAdapter implements MarketplaceDisclosurePort {

    @Override
    public void verifyDisclosurePresent(
            String requestId,
            String offerId,
            String customerRef,
            String currency,
            long principalMinorUnits,
            int termMonths,
            int nominalAnnualRateBps) {
        // Default pass-through for standalone unit/WebMvc tests unless overridden by Postgres disclosure gate.
    }
}
