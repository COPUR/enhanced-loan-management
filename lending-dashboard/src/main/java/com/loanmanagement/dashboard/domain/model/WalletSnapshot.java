package com.loanmanagement.dashboard.domain.model;

import java.time.LocalDate;
import java.util.Objects;

public record WalletSnapshot(
        String tenantId,
        String walletId,
        String customerRef,
        String currency,
        double balanceAed,
        double topUpsTotalAed,
        int topUpCount,
        double checkoutTotalAed,
        double refundsTotalAed,
        double bnplGrantedLimitAed,
        double bnplUtilizedAed,
        double cashbackBalanceAed,
        double cashbackClawedBackAed,
        double nextInstalmentAed,
        LocalDate nextInstalmentDueDate,
        WalletStatus status
) {
    public WalletSnapshot {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(walletId, "walletId must not be null");
        Objects.requireNonNull(customerRef, "customerRef must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(nextInstalmentDueDate, "nextInstalmentDueDate must not be null");
        Objects.requireNonNull(status, "status must not be null");
        if (topUpCount < 0) {
            throw new IllegalArgumentException("topUpCount must be >= 0");
        }
        if (cashbackClawedBackAed < 0.0) {
            throw new IllegalArgumentException("cashbackClawedBackAed must be >= 0");
        }
    }

    public double bnplUtilizationPct() {
        if (bnplGrantedLimitAed <= 0.0) {
            return 0.0;
        }
        return Math.round((bnplUtilizedAed * 100.0 / bnplGrantedLimitAed) * 10.0) / 10.0;
    }
}
