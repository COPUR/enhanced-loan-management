package com.loanmanagement.marketplace.infrastructure.adapter.bank;

import com.loanmanagement.marketplace.domain.model.BankCode;
import org.springframework.stereotype.Component;

@Component
public class YapiKrediPartnerBankAdapter extends AbstractSimulatedPartnerBankAdapter {

    public YapiKrediPartnerBankAdapter() {
        super(BankCode.YAPI_KREDI, "Yapi Kredi", 3_850);
    }
}
