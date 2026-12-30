package com.loanmanagement.runtime.disbursement.validation;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.Set;

/**
 * Twelve-Factor externalizable policy bounds for loan disbursement input validation.
 */
public record DisbursementValidationPolicy(
        BigDecimal minPrincipalAmount,
        BigDecimal maxSingleDisbursementAmount,
        int maxMonetaryScale,
        Set<String> allowedCurrencies,
        Set<String> allowedActorRoles,
        int maxBackdateDays,
        int maxFutureDays,
        int minIdempotencyKeyLength,
        int maxIdempotencyKeyLength
) {
    private static final BigDecimal DEFAULT_MIN_PRINCIPAL = new BigDecimal("0.01");
    private static final BigDecimal DEFAULT_MAX_PRINCIPAL = new BigDecimal("10000000.00");
    private static final Set<String> DEFAULT_CURRENCIES = Set.of("AED", "USD", "EUR", "SAR", "GBP");
    private static final Set<String> DEFAULT_ACTOR_ROLES = Set.of(
            "owner",
            "disbursement-service",
            "lending-operator",
            "treasury-officer"
    );

    public DisbursementValidationPolicy {
        Objects.requireNonNull(minPrincipalAmount, "minPrincipalAmount must not be null");
        Objects.requireNonNull(maxSingleDisbursementAmount, "maxSingleDisbursementAmount must not be null");
        if (minPrincipalAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("minPrincipalAmount must be positive");
        }
        if (maxSingleDisbursementAmount.compareTo(minPrincipalAmount) < 0) {
            throw new IllegalArgumentException("maxSingleDisbursementAmount must be >= minPrincipalAmount");
        }
        if (maxMonetaryScale < 0 || maxMonetaryScale > 4) {
            throw new IllegalArgumentException("maxMonetaryScale must be between 0 and 4");
        }
        if (allowedCurrencies == null || allowedCurrencies.isEmpty()) {
            throw new IllegalArgumentException("allowedCurrencies must not be empty");
        }
        if (allowedActorRoles == null || allowedActorRoles.isEmpty()) {
            throw new IllegalArgumentException("allowedActorRoles must not be empty");
        }
        if (maxBackdateDays < 0 || maxFutureDays < 0) {
            throw new IllegalArgumentException("date window bounds must not be negative");
        }
        if (minIdempotencyKeyLength < 1 || maxIdempotencyKeyLength < minIdempotencyKeyLength || maxIdempotencyKeyLength > 128) {
            throw new IllegalArgumentException("idempotency key length bounds are invalid");
        }
        allowedCurrencies = Set.copyOf(allowedCurrencies);
        allowedActorRoles = Set.copyOf(allowedActorRoles);
    }

    public static DisbursementValidationPolicy defaultPolicy() {
        return new DisbursementValidationPolicy(
                DEFAULT_MIN_PRINCIPAL,
                DEFAULT_MAX_PRINCIPAL,
                2,
                DEFAULT_CURRENCIES,
                DEFAULT_ACTOR_ROLES,
                1,
                30,
                8,
                128
        );
    }
}
