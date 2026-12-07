package com.loanmanagement.bnpl.domain.port;

import com.loanmanagement.bnpl.domain.model.BnplLimitId;
import com.loanmanagement.bnpl.domain.model.MerchantBnplLimit;

import java.util.List;
import java.util.Optional;

public interface BnplLimitRepository {

    MerchantBnplLimit save(MerchantBnplLimit limit);

    Optional<MerchantBnplLimit> findById(BnplLimitId limitId);

    default List<MerchantBnplLimit> findAll() {
        return List.of();
    }
}
