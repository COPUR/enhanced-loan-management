package com.loanmanagement.dashboard.application.view;

import com.loanmanagement.dashboard.domain.model.WalletStatus;

import java.time.LocalDate;

public record WalletSummaryView(
        String walletId,
        String customerRef,
        String currency,
        double balanceAed,
        double topUpsTotalAed,
        double checkoutTotalAed,
        double refundsTotalAed,
        double bnplGrantedLimitAed,
        double bnplUtilizedAed,
        double bnplUtilizationPct,
        double cashbackBalanceAed,
        double nextInstalmentAed,
        LocalDate nextInstalmentDueDate,
        WalletStatus status
) {
}
