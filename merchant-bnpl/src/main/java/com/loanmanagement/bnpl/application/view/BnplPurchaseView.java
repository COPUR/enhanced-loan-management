package com.loanmanagement.bnpl.application.view;

import com.loanmanagement.bnpl.domain.model.BnplFundingRail;

import java.time.Instant;
import java.util.List;

public record BnplPurchaseView(
        String purchaseId,
        String limitId,
        String merchantId,
        String orderId,
        long principalMinorUnits,
        String currency,
        int instalmentsCount,
        BnplFundingRail fundingRail,
        String fundingRef,
        List<BnplInstalmentView> schedule,
        Instant createdAtUtc
) {
    public BnplPurchaseView(
            String purchaseId,
            String limitId,
            String merchantId,
            String orderId,
            long principalMinorUnits,
            String currency,
            int instalmentsCount,
            BnplFundingRail fundingRail,
            List<BnplInstalmentView> schedule,
            Instant createdAtUtc) {
        this(purchaseId, limitId, merchantId, orderId, principalMinorUnits, currency, instalmentsCount, fundingRail, null, schedule, createdAtUtc);
    }
}
