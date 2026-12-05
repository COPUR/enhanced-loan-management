package com.loanmanagement.dashboard.domain.model;

import java.util.Objects;

public record LoanSnapshot(
        String tenantId,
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
        int dueInstalments,
        int onTimeInstalments,
        int daysPastDue,
        DelinquencyBucket delinquencyBucket,
        LoanStatus status
) {
    public LoanSnapshot {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(customerRef, "customerRef must not be null");
        Objects.requireNonNull(lenderName, "lenderName must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(delinquencyBucket, "delinquencyBucket must not be null");
        Objects.requireNonNull(status, "status must not be null");
        if (dueInstalments < 0 || onTimeInstalments < 0 || onTimeInstalments > dueInstalments) {
            throw new IllegalArgumentException("onTimeInstalments must be within [0, dueInstalments]");
        }
    }
}
