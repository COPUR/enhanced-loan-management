package com.loanmanagement.bnpl.domain.port;

import com.loanmanagement.bnpl.domain.model.BnplLimitId;
import com.loanmanagement.bnpl.domain.model.BnplPurchase;
import com.loanmanagement.bnpl.domain.model.BnplPurchaseId;

import java.util.List;
import java.util.Optional;

public interface BnplPurchaseRepository {

    BnplPurchase save(BnplPurchase purchase);

    List<BnplPurchase> findAll();

    default Optional<BnplPurchase> findById(BnplPurchaseId purchaseId) {
        if (purchaseId == null) {
            return Optional.empty();
        }
        return findAll().stream()
                .filter(p -> p.getPurchaseId().equals(purchaseId))
                .findFirst();
    }

    default List<BnplPurchase> findByLimitId(BnplLimitId limitId) {
        if (limitId == null) {
            return List.of();
        }
        return findAll().stream()
                .filter(p -> p.getLimitId().equals(limitId))
                .toList();
    }
}
