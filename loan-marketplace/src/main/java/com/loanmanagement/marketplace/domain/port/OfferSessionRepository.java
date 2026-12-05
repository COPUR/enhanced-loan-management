package com.loanmanagement.marketplace.domain.port;

import com.loanmanagement.marketplace.domain.model.LoanOfferSession;
import com.loanmanagement.marketplace.domain.model.LoanRequestId;

import java.util.List;
import java.util.Optional;

public interface OfferSessionRepository {

    LoanOfferSession save(LoanOfferSession session);

    Optional<LoanOfferSession> findById(LoanRequestId requestId);

    List<LoanOfferSession> findAllOpen();
}
