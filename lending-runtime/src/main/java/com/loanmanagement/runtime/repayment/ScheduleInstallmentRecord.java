package com.loanmanagement.runtime.repayment;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * Immutable schedule installment row tracking scheduled and paid principal/interest amounts.
 */
public record ScheduleInstallmentRecord(
        int installmentNumber,
        BigDecimal scheduledPrincipal,
        BigDecimal scheduledInterest,
        BigDecimal paidPrincipal,
        BigDecimal paidInterest,
        boolean settled
) {
    public ScheduleInstallmentRecord {
        Objects.requireNonNull(scheduledPrincipal, "scheduledPrincipal must not be null");
        Objects.requireNonNull(scheduledInterest, "scheduledInterest must not be null");
        Objects.requireNonNull(paidPrincipal, "paidPrincipal must not be null");
        Objects.requireNonNull(paidInterest, "paidInterest must not be null");
    }
}
