package com.loanmanagement.runtime.origination.choreography;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;
import java.util.Set;

/**
 * Externalizable underwriting and origination policy bounds (Twelve-Factor config).
 */
public record OriginationChoreographyPolicy(
        BigDecimal minPrincipal,
        BigDecimal maxPrincipal,
        int minCreditScore,
        BigDecimal maxDebtToIncomeRatio,
        Set<Integer> allowedTermsMonths,
        Set<String> allowedCurrencies,
        BigDecimal defaultMonthlyRate
) {
    public OriginationChoreographyPolicy {
        Objects.requireNonNull(minPrincipal, "minPrincipal must not be null");
        Objects.requireNonNull(maxPrincipal, "maxPrincipal must not be null");
        Objects.requireNonNull(maxDebtToIncomeRatio, "maxDebtToIncomeRatio must not be null");
        Objects.requireNonNull(allowedTermsMonths, "allowedTermsMonths must not be null");
        Objects.requireNonNull(allowedCurrencies, "allowedCurrencies must not be null");
        Objects.requireNonNull(defaultMonthlyRate, "defaultMonthlyRate must not be null");

        minPrincipal = minPrincipal.setScale(2, RoundingMode.HALF_EVEN);
        maxPrincipal = maxPrincipal.setScale(2, RoundingMode.HALF_EVEN);
        maxDebtToIncomeRatio = maxDebtToIncomeRatio.setScale(4, RoundingMode.HALF_EVEN);
        defaultMonthlyRate = defaultMonthlyRate.setScale(4, RoundingMode.HALF_EVEN);

        if (minPrincipal.compareTo(BigDecimal.ZERO) <= 0 || maxPrincipal.compareTo(minPrincipal) < 0) {
            throw new IllegalArgumentException("Invalid principal bounds");
        }
        if (minCreditScore < 300 || minCreditScore > 850) {
            throw new IllegalArgumentException("minCreditScore must be between 300 and 850");
        }
        if (maxDebtToIncomeRatio.compareTo(BigDecimal.ZERO) <= 0
                || maxDebtToIncomeRatio.compareTo(BigDecimal.ONE) > 0) {
            throw new IllegalArgumentException("maxDebtToIncomeRatio must be in (0, 1]");
        }
        if (allowedTermsMonths.isEmpty() || allowedCurrencies.isEmpty()) {
            throw new IllegalArgumentException("allowedTermsMonths and allowedCurrencies must not be empty");
        }
        if (defaultMonthlyRate.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("defaultMonthlyRate must not be negative");
        }
        allowedTermsMonths = Set.copyOf(allowedTermsMonths);
        allowedCurrencies = Set.copyOf(allowedCurrencies);
    }

    public static OriginationChoreographyPolicy defaults() {
        return new OriginationChoreographyPolicy(
                new BigDecimal("1000.00"),
                new BigDecimal("500000.00"),
                640,
                new BigDecimal("0.4500"),
                Set.of(6, 9, 12, 24, 36, 48, 60),
                Set.of("AED", "TRY", "USD", "EUR"),
                new BigDecimal("0.0030")
        );
    }
}
