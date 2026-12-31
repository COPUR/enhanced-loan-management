package com.loanmanagement.runtime.ddh.multiwallet;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * Thrown when crediting one of a person's Digital Dirham wallets would exceed the collective holding limit
 * across all of that person's active wallets.
 */
public final class DdhCollectiveLimitExceededException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final BigDecimal collectiveBalance;
    private final BigDecimal requestedAmount;
    private final BigDecimal collectiveLimit;
    private final BigDecimal excessAmount;

    public DdhCollectiveLimitExceededException(
            BigDecimal collectiveBalance,
            BigDecimal requestedAmount,
            BigDecimal collectiveLimit,
            BigDecimal excessAmount,
            String message
    ) {
        super(message);
        this.collectiveBalance = Objects.requireNonNull(collectiveBalance, "collectiveBalance");
        this.requestedAmount = Objects.requireNonNull(requestedAmount, "requestedAmount");
        this.collectiveLimit = Objects.requireNonNull(collectiveLimit, "collectiveLimit");
        this.excessAmount = Objects.requireNonNull(excessAmount, "excessAmount");
    }

    public BigDecimal collectiveBalance() {
        return collectiveBalance;
    }

    public BigDecimal requestedAmount() {
        return requestedAmount;
    }

    public BigDecimal collectiveLimit() {
        return collectiveLimit;
    }

    public BigDecimal excessAmount() {
        return excessAmount;
    }
}
