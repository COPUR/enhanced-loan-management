package com.loanmanagement.marketplace.application.view;

import com.loanmanagement.marketplace.domain.model.OfferRequestStatus;

import java.time.Instant;
import java.util.List;

public record OfferMarketplaceSessionView(
        String requestId,
        String customerRef,
        String walletId,
        String currency,
        OfferRequestStatus status,
        Instant preLimitExpiresAtUtc,
        List<PartnerBankOfferView> offers
) {
}
