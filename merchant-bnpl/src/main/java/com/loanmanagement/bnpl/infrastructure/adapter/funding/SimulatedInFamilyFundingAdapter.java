package com.loanmanagement.bnpl.infrastructure.adapter.funding;

import com.loanmanagement.bnpl.domain.model.BnplFundingRail;
import com.loanmanagement.bnpl.domain.port.BnplFundingCollectionPort;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class SimulatedInFamilyFundingAdapter implements BnplFundingCollectionPort {

    private final Set<String> declinedFundingRefs = ConcurrentHashMap.newKeySet();

    public void markFundingRefDeclined(String fundingRef) {
        if (fundingRef != null && !fundingRef.isBlank()) {
            declinedFundingRefs.add(fundingRef.trim());
        }
    }

    public void clearFundingRefDeclined(String fundingRef) {
        if (fundingRef != null && !fundingRef.isBlank()) {
            declinedFundingRefs.remove(fundingRef.trim());
        }
    }

    @Override
    public String collectInstalment(
            BnplFundingRail rail,
            String fundingRef,
            String purchaseId,
            int instalmentNumber,
            long amountMinorUnits,
            String currency) {
        if (declinedFundingRefs.contains(fundingRef)) {
            throw new FundingCollectionException(
                    "FUNDING_RAIL_DECLINED",
                    "In-family rail " + rail + " declined due-date collection for " + fundingRef);
        }
        return "COL-" + rail.name() + "-" + purchaseId + "-" + instalmentNumber;
    }
}
