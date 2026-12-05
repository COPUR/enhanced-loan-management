package com.loanmanagement.marketplace.domain.port;

import com.loanmanagement.marketplace.domain.model.BankCode;

public record PartnerBankQuote(
        BankCode bankCode,
        String bankName,
        long principalMinorUnits,
        String currency,
        int termMonths,
        int nominalAnnualRateBps,
        int bsmvRateBps,
        int kkdfRateBps
) {
}
