package com.loanmanagement.marketplace.infrastructure.adapter.persistence;

import com.loanmanagement.marketplace.domain.model.LoanDisbursement;
import com.loanmanagement.marketplace.domain.port.DisbursementRepository;
import org.springframework.stereotype.Repository;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Repository
public class InMemoryDisbursementRepository implements DisbursementRepository {

    private final Map<String, LoanDisbursement> disbursements = new ConcurrentHashMap<>();

    @Override
    public LoanDisbursement save(LoanDisbursement disbursement) {
        disbursements.put(disbursement.getDisbursementId(), disbursement);
        return disbursement;
    }
}
