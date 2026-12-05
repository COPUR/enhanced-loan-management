package com.loanmanagement.bnpl.domain.port;

import com.loanmanagement.bnpl.domain.model.BnplFundingRail;

public interface BnplFundingCollectionPort {

    String collectInstalment(
            BnplFundingRail rail,
            String fundingRef,
            String purchaseId,
            int instalmentNumber,
            long amountMinorUnits,
            String currency);

    final class FundingCollectionException extends RuntimeException {
        private final String reasonCode;

        public FundingCollectionException(String reasonCode, String message) {
            super(message);
            this.reasonCode = reasonCode;
        }

        public String reasonCode() {
            return reasonCode;
        }
    }
}
