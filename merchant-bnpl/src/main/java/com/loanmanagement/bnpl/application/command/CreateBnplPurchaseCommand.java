package com.loanmanagement.bnpl.application.command;

import com.loanmanagement.bnpl.domain.model.BnplFundingRail;

import java.time.LocalDate;

public record CreateBnplPurchaseCommand(
        String limitId,
        String orderId,
        long amountMinorUnits,
        String currency,
        int instalmentsCount,
        BnplFundingRail fundingRail,
        String fundingRef,
        LocalDate purchaseDate
) {
}
