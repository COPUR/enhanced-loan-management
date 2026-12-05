package com.loanmanagement.marketplace.infrastructure.adapter.bank;

import com.loanmanagement.marketplace.domain.model.BankCode;
import org.springframework.stereotype.Component;

@Component
public class IsbankPartnerBankAdapter extends AbstractSimulatedPartnerBankAdapter {

    public IsbankPartnerBankAdapter() {
        super(BankCode.ISBANK, "Isbank", 4_190);
    }
}
