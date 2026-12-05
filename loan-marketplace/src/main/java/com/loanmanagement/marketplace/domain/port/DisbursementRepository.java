package com.loanmanagement.marketplace.domain.port;

import com.loanmanagement.marketplace.domain.model.LoanDisbursement;

public interface DisbursementRepository {

    LoanDisbursement save(LoanDisbursement disbursement);
}
