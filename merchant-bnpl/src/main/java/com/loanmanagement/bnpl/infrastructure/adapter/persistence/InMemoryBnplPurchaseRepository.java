package com.loanmanagement.bnpl.infrastructure.adapter.persistence;

import com.loanmanagement.bnpl.domain.model.BnplLimitId;
import com.loanmanagement.bnpl.domain.model.BnplPurchase;
import com.loanmanagement.bnpl.domain.model.BnplPurchaseId;
import com.loanmanagement.bnpl.domain.port.BnplPurchaseRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Repository
public class InMemoryBnplPurchaseRepository implements BnplPurchaseRepository {

    private final Map<String, BnplPurchase> purchases = new ConcurrentHashMap<>();

    @Override
    public BnplPurchase save(BnplPurchase purchase) {
        purchases.put(purchase.getPurchaseId().getValue(), purchase);
        return purchase;
    }

    @Override
    public List<BnplPurchase> findAll() {
        return List.copyOf(purchases.values());
    }

    @Override
    public Optional<BnplPurchase> findById(BnplPurchaseId purchaseId) {
        return purchaseId == null ? Optional.empty() : Optional.ofNullable(purchases.get(purchaseId.getValue()));
    }

    @Override
    public List<BnplPurchase> findByLimitId(BnplLimitId limitId) {
        if (limitId == null) {
            return List.of();
        }
        return purchases.values().stream()
                .filter(p -> limitId.equals(p.getLimitId()))
                .toList();
    }
}
