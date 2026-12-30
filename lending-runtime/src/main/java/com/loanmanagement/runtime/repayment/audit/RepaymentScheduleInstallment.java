package com.loanmanagement.runtime.repayment.audit;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

/**
 * Immutable amortization schedule installment with exact scale-2 BigDecimal principal and interest amounts.
 */
public record RepaymentScheduleInstallment(
        int installmentNumber,
        BigDecimal scheduledPrincipal,
        BigDecimal scheduledInterest,
        BigDecimal paidPrincipal,
        BigDecimal paidInterest
) {
    private static final int SCALE = 2;

    public RepaymentScheduleInstallment {
        if (installmentNumber < 1) {
            throw new IllegalArgumentException("installmentNumber must be >= 1");
        }
        Objects.requireNonNull(scheduledPrincipal, "scheduledPrincipal must not be null");
        Objects.requireNonNull(scheduledInterest, "scheduledInterest must not be null");
        Objects.requireNonNull(paidPrincipal, "paidPrincipal must not be null");
        Objects.requireNonNull(paidInterest, "paidInterest must not be null");

        scheduledPrincipal = scheduledPrincipal.setScale(SCALE, RoundingMode.HALF_EVEN);
        scheduledInterest = scheduledInterest.setScale(SCALE, RoundingMode.HALF_EVEN);
        paidPrincipal = paidPrincipal.setScale(SCALE, RoundingMode.HALF_EVEN);
        paidInterest = paidInterest.setScale(SCALE, RoundingMode.HALF_EVEN);

        if (scheduledPrincipal.signum() < 0 || scheduledInterest.signum() < 0) {
            throw new IllegalArgumentException("scheduled principal and interest must be non-negative");
        }
        if (paidPrincipal.signum() < 0 || paidInterest.signum() < 0) {
            throw new IllegalArgumentException("paid principal and interest must be non-negative");
        }
    }

    public BigDecimal remainingPrincipal() {
        return scheduledPrincipal.subtract(paidPrincipal).setScale(SCALE, RoundingMode.HALF_EVEN);
    }

    public BigDecimal remainingInterest() {
        return scheduledInterest.subtract(paidInterest).setScale(SCALE, RoundingMode.HALF_EVEN);
    }

    public BigDecimal remainingTotal() {
        return remainingPrincipal().add(remainingInterest()).setScale(SCALE, RoundingMode.HALF_EVEN);
    }

    public RepaymentScheduleInstallment withAdditionalPayments(BigDecimal addPrincipal, BigDecimal addInterest) {
        return new RepaymentScheduleInstallment(
                installmentNumber,
                scheduledPrincipal,
                scheduledInterest,
                paidPrincipal.add(addPrincipal).setScale(SCALE, RoundingMode.HALF_EVEN),
                paidInterest.add(addInterest).setScale(SCALE, RoundingMode.HALF_EVEN)
        );
    }
}
