package com.loanmanagement.runtime.ratediscount;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Result of applying a verified salary transfer interest rate discount.
 */
public record RateDiscountResult(
        UUID tenantId,
        UUID loanId,
        BigDecimal previousRate,
        BigDecimal appliedDiscount,
        BigDecimal newRate,
        long newVersion,
        RateDiscountOutboxEvent outboxEvent
) {
    public RateDiscountResult {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(previousRate, "previousRate must not be null");
        Objects.requireNonNull(appliedDiscount, "appliedDiscount must not be null");
        Objects.requireNonNull(newRate, "newRate must not be null");
        Objects.requireNonNull(outboxEvent, "outboxEvent must not be null");
    }
}
