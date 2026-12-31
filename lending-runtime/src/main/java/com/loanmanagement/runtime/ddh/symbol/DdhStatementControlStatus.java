package com.loanmanagement.runtime.ddh.symbol;

/**
 * Explicit BIAN Control Record lifecycle states for Digital Dirham statements (ELMS-71).
 */
public enum DdhStatementControlStatus {
    INITIATED,
    BOOKED,
    SETTLED,
    REVERSED;

    public boolean isActive() {
        return this != REVERSED;
    }
}
