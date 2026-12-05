package com.loanmanagement.marketplace.infrastructure.adapter.bank;

import com.loanmanagement.marketplace.domain.model.BankCode;
import com.loanmanagement.marketplace.domain.port.PartnerBankAdapterPort;
import com.loanmanagement.marketplace.domain.port.PartnerBankApprovalResult;
import com.loanmanagement.marketplace.domain.port.PartnerBankQuote;

import java.time.Instant;
import java.util.UUID;

abstract class AbstractSimulatedPartnerBankAdapter implements PartnerBankAdapterPort {

    private static final int DEFAULT_BSMV_BPS = 1_500;
    private static final int DEFAULT_KKDF_BPS = 1_500;

    private final BankCode bankCode;
    private final String bankName;
    private final int nominalAnnualRateBps;

    protected AbstractSimulatedPartnerBankAdapter(BankCode bankCode, String bankName, int nominalAnnualRateBps) {
        this.bankCode = bankCode;
        this.bankName = bankName;
        this.nominalAnnualRateBps = nominalAnnualRateBps;
    }

    @Override
    public BankCode bankCode() {
        return bankCode;
    }

    @Override
    public PartnerBankQuote requestQuote(String customerRef, long amountMinorUnits, String currency, int termMonths) {
        return new PartnerBankQuote(
                bankCode,
                bankName,
                amountMinorUnits,
                currency,
                termMonths,
                nominalAnnualRateBps,
                DEFAULT_BSMV_BPS,
                DEFAULT_KKDF_BPS);
    }

    @Override
    public PartnerBankApprovalResult approveAndDisburse(
            String requestId,
            String offerId,
            String customerRef,
            long amountMinorUnits,
            String currency) {
        String ref = "BNK-" + bankCode.name() + "-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        return new PartnerBankApprovalResult(ref, Instant.now());
    }

    @Override
    public String returnDisbursedFunds(
            String disbursementId,
            String bankChannelRef,
            long amountMinorUnits,
            String currency,
            String reasonCode) {
        return "RET-" + bankCode.name() + "-" + disbursementId;
    }
}
