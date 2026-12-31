package com.loanmanagement.runtime.ddh.multiwallet;

/**
 * Digital Dirham (DDH) holder classifications per CBUAE two-tier intermediated access model.
 * Eligible tiers have collective holding limits applied across all of a holder's wallets;
 * restricted/disallowed holder types are explicitly refused.
 */
public enum DdhHolderType {
    RESIDENT_INDIVIDUAL(true),
    UAE_CORPORATE(true),
    TOURIST_VISITOR(true),
    GOVERNMENT_ENTITY(true),
    SANCTIONED_ENTITY(false),
    UNLICENSED_FOREIGN_FI(false),
    ANONYMOUS_BEARER(false);

    private final boolean eligible;

    DdhHolderType(boolean eligible) {
        this.eligible = eligible;
    }

    public boolean isEligible() {
        return eligible;
    }
}
