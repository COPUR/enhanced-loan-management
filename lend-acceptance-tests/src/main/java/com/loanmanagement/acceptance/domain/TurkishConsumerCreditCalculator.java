package com.loanmanagement.acceptance.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic Turkish consumer-credit calculator enforcing integer minor-unit
 * BSMV (15%), KKDF (15%), effective APR, and exact instalment sum parity.
 */
public final class TurkishConsumerCreditCalculator {

    public static final int DEFAULT_BSMV_BPS = 1_500;
    public static final int DEFAULT_KKDF_BPS = 1_500;

    private TurkishConsumerCreditCalculator() {
    }

    public record DisclosureComputation(
            long principalMinor,
            int termMonths,
            int monthlyRateBps,
            int annualNominalRateBps,
            int effectiveAnnualAprBps,
            int bsmvBps,
            int kkdfBps,
            long totalInterestMinor,
            long bsmvMinor,
            long kkdfMinor,
            long totalRepaymentMinor,
            List<ScheduleLine> schedule
    ) {
    }

    public record ScheduleLine(
            int installmentNumber,
            LocalDate dueDate,
            long amountMinor
    ) {
    }

    public static DisclosureComputation calculate(
            long principalMinor,
            int monthlyRateBps,
            int termMonths,
            LocalDate startDate) {
        if (principalMinor <= 0 || monthlyRateBps <= 0 || termMonths <= 0) {
            throw new IllegalArgumentException("principalMinor, monthlyRateBps, and termMonths must be positive");
        }
        int annualNominalRateBps = monthlyRateBps * 12;

        long totalInterestMinor = BigDecimal.valueOf(principalMinor)
                .multiply(BigDecimal.valueOf(monthlyRateBps))
                .multiply(BigDecimal.valueOf(termMonths))
                .divide(BigDecimal.valueOf(10_000L), 0, RoundingMode.HALF_UP)
                .longValueExact();

        long bsmvMinor = BigDecimal.valueOf(totalInterestMinor)
                .multiply(BigDecimal.valueOf(DEFAULT_BSMV_BPS))
                .divide(BigDecimal.valueOf(10_000L), 0, RoundingMode.HALF_UP)
                .longValueExact();

        long kkdfMinor = BigDecimal.valueOf(totalInterestMinor)
                .multiply(BigDecimal.valueOf(DEFAULT_KKDF_BPS))
                .divide(BigDecimal.valueOf(10_000L), 0, RoundingMode.HALF_UP)
                .longValueExact();

        long totalCostMinor = Math.addExact(totalInterestMinor, Math.addExact(bsmvMinor, kkdfMinor));
        long totalRepaymentMinor = Math.addExact(principalMinor, totalCostMinor);

        double effectiveMonthlyRate = (monthlyRateBps / 10_000.0d) * 1.30d;
        int effectiveAnnualAprBps = (int) Math.round((Math.pow(1.0d + effectiveMonthlyRate, 12) - 1.0d) * 10_000.0d);

        long baseInstallment = totalRepaymentMinor / termMonths;
        long remainder = totalRepaymentMinor % termMonths;
        List<ScheduleLine> schedule = new ArrayList<>(termMonths);
        for (int i = 1; i <= termMonths; i++) {
            long amount = baseInstallment + (i <= remainder ? 1L : 0L);
            schedule.add(new ScheduleLine(i, startDate.plusMonths(i), amount));
        }

        return new DisclosureComputation(
                principalMinor,
                termMonths,
                monthlyRateBps,
                annualNominalRateBps,
                effectiveAnnualAprBps,
                DEFAULT_BSMV_BPS,
                DEFAULT_KKDF_BPS,
                totalInterestMinor,
                bsmvMinor,
                kkdfMinor,
                totalRepaymentMinor,
                List.copyOf(schedule));
    }

    public static long parseMinorUnits(String decimalText) {
        return new BigDecimal(decimalText.trim())
                .movePointRight(2)
                .setScale(0, RoundingMode.HALF_UP)
                .longValueExact();
    }

    public static int parseBpsFromPercent(String percentText) {
        return new BigDecimal(percentText.trim())
                .multiply(BigDecimal.valueOf(100))
                .setScale(0, RoundingMode.HALF_UP)
                .intValueExact();
    }
}
