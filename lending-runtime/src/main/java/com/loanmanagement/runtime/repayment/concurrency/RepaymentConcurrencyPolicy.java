package com.loanmanagement.runtime.repayment.concurrency;

import java.util.Objects;
import java.util.Set;

/**
 * Externalizable Twelve-Factor concurrency guard policy for loan repayment schedule reconciliation.
 */
public record RepaymentConcurrencyPolicy(
        int maxConcurrentWorkersPerTenant,
        long lockAcquisitionTimeoutMillis,
        long leaseDurationSeconds,
        int maxIdempotencyKeyLength,
        int maxCorrelationIdLength,
        Set<String> allowedActorRoles
) {
    private static final Set<String> DEFAULT_ALLOWED_ROLES = Set.of(
            "owner",
            "servicing-operator",
            "compliance-auditor"
    );

    public RepaymentConcurrencyPolicy {
        if (maxConcurrentWorkersPerTenant < 1) {
            throw new IllegalArgumentException("maxConcurrentWorkersPerTenant must be >= 1");
        }
        if (lockAcquisitionTimeoutMillis < 1L) {
            throw new IllegalArgumentException("lockAcquisitionTimeoutMillis must be >= 1");
        }
        if (leaseDurationSeconds < 1L) {
            throw new IllegalArgumentException("leaseDurationSeconds must be >= 1");
        }
        if (maxIdempotencyKeyLength < 1) {
            throw new IllegalArgumentException("maxIdempotencyKeyLength must be >= 1");
        }
        if (maxCorrelationIdLength < 1) {
            throw new IllegalArgumentException("maxCorrelationIdLength must be >= 1");
        }
        Objects.requireNonNull(allowedActorRoles, "allowedActorRoles must not be null");
        if (allowedActorRoles.isEmpty()) {
            throw new IllegalArgumentException("allowedActorRoles must not be empty");
        }
        for (String role : allowedActorRoles) {
            if (role == null || role.isBlank()) {
                throw new IllegalArgumentException("allowedActorRoles must not contain blank roles");
            }
        }
        allowedActorRoles = Set.copyOf(allowedActorRoles);
    }

    public static RepaymentConcurrencyPolicy defaults() {
        return new RepaymentConcurrencyPolicy(
                8,
                2_000L,
                30L,
                128,
                128,
                DEFAULT_ALLOWED_ROLES
        );
    }
}
