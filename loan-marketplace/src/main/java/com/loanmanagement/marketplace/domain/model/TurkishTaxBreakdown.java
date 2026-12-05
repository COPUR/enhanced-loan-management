package com.loanmanagement.marketplace.domain.model;

import java.math.BigDecimal;
import java.math.RoundingMode;

public record TurkishTaxBreakdown(
        long bsmvMinorUnits,
        long kkdfMinorUnits,
        int bsmvRateBps,
        int kkdfRateBps,
        int effectiveAnnualAprBps,
        long totalInterestMinorUnits,
        long monthlyInstallmentMinorUnits,
        long totalRepaymentMinorUnits
) {

    public static TurkishTaxBreakdown calculate(
            long principalMinorUnits,
            int termMonths,
            int annualNominalRateBps,
            int bsmvRateBps,
            int kkdfRateBps) {
        if (principalMinorUnits <= 0 || termMonths <= 0 || annualNominalRateBps <= 0) {
            throw new IllegalArgumentException("Principal, termMonths, and rate must be positive");
        }
        long totalInterest = BigDecimal.valueOf(principalMinorUnits)
                .multiply(BigDecimal.valueOf(annualNominalRateBps))
                .multiply(BigDecimal.valueOf(termMonths))
                .divide(BigDecimal.valueOf(120_000L), 0, RoundingMode.HALF_UP)
                .longValueExact();

        long bsmv = BigDecimal.valueOf(totalInterest)
                .multiply(BigDecimal.valueOf(bsmvRateBps))
                .divide(BigDecimal.valueOf(10_000L), 0, RoundingMode.HALF_UP)
                .longValueExact();

        long kkdf = BigDecimal.valueOf(totalInterest)
                .multiply(BigDecimal.valueOf(kkdfRateBps))
                .divide(BigDecimal.valueOf(10_000L), 0, RoundingMode.HALF_UP)
                .longValueExact();

        long totalCost = Math.addExact(totalInterest, Math.addExact(bsmv, kkdf));
        long totalRepayment = Math.addExact(principalMinorUnits, totalCost);
        long monthlyInstallment = (totalRepayment + termMonths - 1L) / termMonths;

        int effectiveAnnualAprBps = BigDecimal.valueOf(totalCost)
                .multiply(BigDecimal.valueOf(120_000L))
                .divide(BigDecimal.valueOf(principalMinorUnits).multiply(BigDecimal.valueOf(termMonths)),
                        0, RoundingMode.HALF_UP)
                .intValueExact();

        return new TurkishTaxBreakdown(
                bsmv,
                kkdf,
                bsmvRateBps,
                kkdfRateBps,
                effectiveAnnualAprBps,
                totalInterest,
                monthlyInstallment,
                totalRepayment);
    }
}
