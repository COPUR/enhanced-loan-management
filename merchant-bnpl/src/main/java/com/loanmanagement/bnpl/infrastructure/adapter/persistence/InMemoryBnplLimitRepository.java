package com.loanmanagement.bnpl.infrastructure.adapter.persistence;

import com.loanmanagement.bnpl.domain.model.BnplLimitId;
import com.loanmanagement.bnpl.domain.model.MerchantBnplLimit;
import com.loanmanagement.bnpl.domain.port.BnplLimitRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Repository
public class InMemoryBnplLimitRepository implements BnplLimitRepository {

    private final Map<String, MerchantBnplLimit> limits = new ConcurrentHashMap<>();

    @Override
    public MerchantBnplLimit save(MerchantBnplLimit limit) {
        limits.put(limit.getLimitId().getValue(), limit);
        return limit;
    }

    @Override
    public Optional<MerchantBnplLimit> findById(BnplLimitId limitId) {
        return Optional.ofNullable(limits.get(limitId.getValue()));
    }

    @Override
    public List<MerchantBnplLimit> findAll() {
        return List.copyOf(limits.values());
    }
}
