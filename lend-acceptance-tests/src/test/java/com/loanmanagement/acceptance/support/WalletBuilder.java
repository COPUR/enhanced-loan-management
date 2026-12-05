package com.loanmanagement.acceptance.support;

import com.loanmanagement.acceptance.application.LendContracts.OpenWalletRequest;
import com.loanmanagement.acceptance.application.LendContracts.TopUpWalletRequest;

public final class WalletBuilder {

    private String walletId = "WL-1";
    private String customerRef = "s-1";
    private String currency = "TRY";
    private long topUpMinorUnits = 0L;
    private String idempotencyKey = "TU-SEED-1";

    private WalletBuilder() {
    }

    public static WalletBuilder aWallet() {
        return new WalletBuilder();
    }

    public WalletBuilder withWalletId(String walletId) {
        this.walletId = walletId;
        return this;
    }

    public WalletBuilder withCustomerRef(String customerRef) {
        this.customerRef = customerRef;
        return this;
    }

    public WalletBuilder withCurrency(String currency) {
        this.currency = currency;
        return this;
    }

    public WalletBuilder withInitialTopUpMinorUnits(long topUpMinorUnits) {
        this.topUpMinorUnits = topUpMinorUnits;
        return this;
    }

    public WalletBuilder withIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
        return this;
    }

    public OpenWalletRequest buildOpenRequest() {
        return new OpenWalletRequest(walletId, customerRef, currency);
    }

    public TopUpWalletRequest buildTopUpRequest() {
        return new TopUpWalletRequest(topUpMinorUnits, currency, "CARD", "card-ref-" + idempotencyKey);
    }

    public String walletId() {
        return walletId;
    }

    public String customerRef() {
        return customerRef;
    }
}
