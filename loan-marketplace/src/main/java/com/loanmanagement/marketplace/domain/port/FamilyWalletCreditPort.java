package com.loanmanagement.marketplace.domain.port;

public interface FamilyWalletCreditPort {

    void creditDisbursedLoan(String walletId, String disbursementId, long amountMinorUnits, String currency);

    final class WalletCreditException extends RuntimeException {
        private final String reasonCode;

        public WalletCreditException(String reasonCode, String message) {
            super(message);
            this.reasonCode = reasonCode;
        }

        public String reasonCode() {
            return reasonCode;
        }
    }
}
