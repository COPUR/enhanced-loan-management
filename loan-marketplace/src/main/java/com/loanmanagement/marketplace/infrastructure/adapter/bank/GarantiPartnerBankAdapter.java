package com.loanmanagement.marketplace.infrastructure.adapter.bank;

import com.loanmanagement.marketplace.domain.model.BankCode;
import org.springframework.stereotype.Component;

@Component
public class GarantiPartnerBankAdapter extends AbstractSimulatedPartnerBankAdapter {

    public GarantiPartnerBankAdapter() {
        super(BankCode.GARANTI, "Garanti BBVA", 3_490);
    }
}
