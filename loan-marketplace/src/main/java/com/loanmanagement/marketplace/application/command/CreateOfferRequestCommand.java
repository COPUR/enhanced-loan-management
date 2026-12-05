package com.loanmanagement.marketplace.application.command;

public record CreateOfferRequestCommand(
        String customerRef,
        String walletId,
        long requestedAmountMinorUnits,
        String currency,
        int termMonths,
        boolean consentGranted,
        boolean dryRun
) {
}
