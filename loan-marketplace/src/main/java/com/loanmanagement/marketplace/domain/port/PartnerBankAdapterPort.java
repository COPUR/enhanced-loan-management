package com.loanmanagement.marketplace.domain.port;

import com.loanmanagement.marketplace.domain.model.BankCode;

public interface PartnerBankAdapterPort {

    BankCode bankCode();

    PartnerBankQuote requestQuote(String customerRef, long amountMinorUnits, String currency, int termMonths);

    PartnerBankApprovalResult approveAndDisburse(
            String requestId,
            String offerId,
            String customerRef,
            long amountMinorUnits,
            String currency);

    String returnDisbursedFunds(
            String disbursementId,
            String bankChannelRef,
            long amountMinorUnits,
            String currency,
            String reasonCode);
}
