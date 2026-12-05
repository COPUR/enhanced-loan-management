package com.loanmanagement.marketplace.application.view;

import com.loanmanagement.marketplace.domain.model.OfferStatus;

import java.time.Instant;

public record PartnerBankOfferView(
        String offerId,
        String bankCode,
        String bankName,
        long principalMinorUnits,
        String currency,
        int termMonths,
        int nominalAnnualRateBps,
        OfferStatus status,
        Instant expiresAtUtc,
        TurkishTaxBreakdownView taxBreakdown
) {
}
