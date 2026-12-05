package com.loanmanagement.acceptance.infrastructure;

import com.loanmanagement.acceptance.application.LendCoreService;
import com.loanmanagement.marketplace.domain.port.FamilyWalletCreditPort;

public class PostgresFamilyWalletCreditAdapter implements FamilyWalletCreditPort {

    private final LendCoreService lendCoreService;

    public PostgresFamilyWalletCreditAdapter(LendCoreService lendCoreService) {
        this.lendCoreService = lendCoreService;
    }

    @Override
    public void creditDisbursedLoan(String walletId, String disbursementId, long amountMinorUnits, String currency) {
        boolean credited = lendCoreService.creditDisbursedLoanToWallet(walletId, amountMinorUnits);
        if (!credited) {
            throw new WalletCreditException(
                    "WALLET_CLOSED_OR_FROZEN",
                    "Family wallet cannot be credited because it is closed or frozen: " + walletId);
        }
    }
}
