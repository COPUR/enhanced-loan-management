package com.loanmanagement.dashboard.domain.model;

import java.util.Objects;

public record LoanSnapshot(
        String loanId,
        String customerRef,
        String lenderName,
        String currency,
        double principalAed,
        double aprPct,
        int termMonths,
        double monthlyInstalmentAed,
        int paidInstalments,
        int totalInstalments,
        int daysPastDue,
        DelinquencyBucket delinquencyBucket,
        LoanStatus status
) {
    public LoanSnapshot {
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(customerRef, "customerRef must not be null");
        Objects.requireNonNull(lenderName, "lenderName must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(delinquencyBucket, "delinquencyBucket must not be null");
        Objects.requireNonNull(status, "status must not be null");
    }
}
