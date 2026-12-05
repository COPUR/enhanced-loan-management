package com.loanmanagement.marketplace.application.view;

public record TurkishTaxBreakdownView(
        long bsmvMinorUnits,
        long kkdfMinorUnits,
        int bsmvRateBps,
        int kkdfRateBps,
        int effectiveAnnualAprBps,
        long totalInterestMinorUnits,
        long monthlyInstallmentMinorUnits,
        long totalRepaymentMinorUnits
) {
}
