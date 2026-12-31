package com.loanmanagement.runtime.ddh.multiwallet;

/**
 * Explicit BIAN Control Record states for a Digital Dirham retail/wholesale wallet fulfilment.
 */
public enum DdhWalletControlStatus {
    INITIATED,
    BOOKED,
    SETTLED,
    REVERSED;

    public boolean isActiveForCollectiveLimit() {
        return this == INITIATED || this == BOOKED || this == SETTLED;
    }
}
