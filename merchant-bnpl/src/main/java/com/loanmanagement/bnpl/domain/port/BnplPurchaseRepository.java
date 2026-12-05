package com.loanmanagement.bnpl.domain.port;

import com.loanmanagement.bnpl.domain.model.BnplPurchase;

import java.util.List;

public interface BnplPurchaseRepository {

    BnplPurchase save(BnplPurchase purchase);

    List<BnplPurchase> findAll();
}
