package com.loanmanagement.bnpl.infrastructure.adapter.persistence;

import com.loanmanagement.bnpl.domain.model.BnplPurchase;
import com.loanmanagement.bnpl.domain.port.BnplPurchaseRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;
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
}
