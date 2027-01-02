package com.loanmanagement.runtime.repayment.validation;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.Set;

/**
 * Twelve-Factor externalizable policy bounds for loan repayment reconciliation input validation.
 */
public record RepaymentValidationPolicy(
        BigDecimal minPaymentAmount,
        BigDecimal maxSinglePaymentAmount,
        int maxMonetaryScale,
        Set<String> allowedCurrencies,
        Set<String> allowedPaymentChannels,
        Set<String> allowedActorRoles,
        int maxBackdateDays,
        int maxFutureDays,
        int minIdempotencyKeyLength,
        int maxIdempotencyKeyLength
) {
    private static final BigDecimal DEFAULT_MIN_PAYMENT = new BigDecimal("0.01");
    private static final BigDecimal DEFAULT_MAX_PAYMENT = new BigDecimal("10000000.00");
    private static final Set<String> DEFAULT_CURRENCIES = Set.of("AED", "USD", "EUR", "SAR", "GBP");
    private static final Set<String> DEFAULT_PAYMENT_CHANNELS = Set.of(
            "BANK_TRANSFER",
            "DIRECT_DEBIT",
            "CARD",
            "WALLET",
            "INSTANT_RAIL"
    );
    private static final Set<String> DEFAULT_ACTOR_ROLES = Set.of(
            "owner",
            "repayment-service",
            "lending-operator",
            "treasury-officer",
            "servicing-agent"
    );

    public RepaymentValidationPolicy {
        Objects.requireNonNull(minPaymentAmount, "minPaymentAmount must not be null");
        Objects.requireNonNull(maxSinglePaymentAmount, "maxSinglePaymentAmount must not be null");
        if (minPaymentAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("minPaymentAmount must be positive");
        }
        if (maxSinglePaymentAmount.compareTo(minPaymentAmount) < 0) {
            throw new IllegalArgumentException("maxSinglePaymentAmount must be >= minPaymentAmount");
        }
        if (maxMonetaryScale < 0 || maxMonetaryScale > 4) {
            throw new IllegalArgumentException("maxMonetaryScale must be between 0 and 4");
        }
        if (allowedCurrencies == null || allowedCurrencies.isEmpty()) {
            throw new IllegalArgumentException("allowedCurrencies must not be empty");
        }
        if (allowedPaymentChannels == null || allowedPaymentChannels.isEmpty()) {
            throw new IllegalArgumentException("allowedPaymentChannels must not be empty");
        }
        if (allowedActorRoles == null || allowedActorRoles.isEmpty()) {
            throw new IllegalArgumentException("allowedActorRoles must not be empty");
        }
        if (maxBackdateDays < 0 || maxFutureDays < 0) {
            throw new IllegalArgumentException("date window bounds must not be negative");
        }
        if (minIdempotencyKeyLength < 1 || maxIdempotencyKeyLength < minIdempotencyKeyLength
                || maxIdempotencyKeyLength > 128) {
            throw new IllegalArgumentException("idempotency key length bounds are invalid");
        }
        allowedCurrencies = Set.copyOf(allowedCurrencies);
        allowedPaymentChannels = Set.copyOf(allowedPaymentChannels);
        allowedActorRoles = Set.copyOf(allowedActorRoles);
    }

    public static RepaymentValidationPolicy defaultPolicy() {
        return new RepaymentValidationPolicy(
                DEFAULT_MIN_PAYMENT,
                DEFAULT_MAX_PAYMENT,
                2,
                DEFAULT_CURRENCIES,
                DEFAULT_PAYMENT_CHANNELS,
                DEFAULT_ACTOR_ROLES,
                1,
                30,
                8,
                128
        );
    }
}
