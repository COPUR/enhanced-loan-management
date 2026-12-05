package com.loanmanagement.dashboard.application.view;

import com.loanmanagement.dashboard.domain.model.DelinquencyBucket;
import com.loanmanagement.dashboard.domain.model.LoanStatus;

public record LoanSummaryView(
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
}
