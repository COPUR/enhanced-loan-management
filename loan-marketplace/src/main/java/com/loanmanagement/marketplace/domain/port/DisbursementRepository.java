package com.loanmanagement.marketplace.domain.port;

import com.loanmanagement.marketplace.domain.model.LoanDisbursement;
import com.loanmanagement.marketplace.domain.model.LoanRequestId;
import com.loanmanagement.marketplace.domain.model.OfferId;

import java.util.Optional;

public interface DisbursementRepository {

    LoanDisbursement save(LoanDisbursement disbursement);

    Optional<LoanDisbursement> findByRequestIdAndOfferId(LoanRequestId requestId, OfferId offerId);
}
