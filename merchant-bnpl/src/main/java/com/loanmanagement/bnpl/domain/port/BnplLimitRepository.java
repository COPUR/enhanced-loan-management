package com.loanmanagement.bnpl.domain.port;

import com.loanmanagement.bnpl.domain.model.BnplLimitId;
import com.loanmanagement.bnpl.domain.model.MerchantBnplLimit;

import java.util.Optional;

public interface BnplLimitRepository {

    MerchantBnplLimit save(MerchantBnplLimit limit);

    Optional<MerchantBnplLimit> findById(BnplLimitId limitId);
}
