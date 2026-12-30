package com.loanmanagement.runtime.repayment;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * Immutable schedule installment row tracking scheduled vs paid principal and interest.
 */
public record ScheduleInstallmentRecord(
        int installmentNumber,
        BigDecimal scheduledPrincipal,
        BigDecimal scheduledInterest,
        BigDecimal paidPrincipal,
        BigDecimal paidInterest,
        boolean settled) {

    public ScheduleInstallmentRecord {
        if (installmentNumber <= 0) {
            throw new IllegalArgumentException("installmentNumber must be positive");
        }
        scheduledPrincipal = normalize(scheduledPrincipal, "scheduledPrincipal");
        scheduledInterest = normalize(scheduledInterest, "scheduledInterest");
        paidPrincipal = normalize(paidPrincipal, "paidPrincipal");
        paidInterest = normalize(paidInterest, "paidInterest");
        if (paidPrincipal.compareTo(scheduledPrincipal) > 0 || paidInterest.compareTo(scheduledInterest) > 0) {
            throw new IllegalArgumentException("paid amount cannot exceed scheduled amount");
        }
    }

    public BigDecimal remainingInterest() {
        return scheduledInterest.subtract(paidInterest).setScale(2, RoundingMode.HALF_EVEN);
    }

    public BigDecimal remainingPrincipal() {
        return scheduledPrincipal.subtract(paidPrincipal).setScale(2, RoundingMode.HALF_EVEN);
    }

    private static BigDecimal normalize(BigDecimal value, String fieldName) {
        Objects.requireNonNull(value, fieldName + " is required");
        if (value.signum() < 0) {
            throw new IllegalArgumentException(fieldName + " must be non-negative");
        }
        return value.setScale(2, RoundingMode.HALF_EVEN);
    }
}
