package com.loanmanagement.runtime.disbursement.concurrencyguard;

import java.util.Objects;
import java.util.Set;

/**
 * Externalizable twelve-factor configuration policy for loan disbursement concurrency control,
 * lease TTL, fencing-token guards, and actor role allow-listing.
 */
public record DisbursementConcurrencyControlPolicy(
        int maxConcurrentWorkersPerTenant,
        long lockAcquisitionTimeoutMillis,
        long leaseTtlSeconds,
        int maxIdempotencyKeyLength,
        int maxCorrelationIdLength,
        Set<String> allowedActorRoles
) {
    public DisbursementConcurrencyControlPolicy {
        if (maxConcurrentWorkersPerTenant < 1) {
            throw new IllegalArgumentException("maxConcurrentWorkersPerTenant must be >= 1");
        }
        if (lockAcquisitionTimeoutMillis < 1L) {
            throw new IllegalArgumentException("lockAcquisitionTimeoutMillis must be >= 1");
        }
        if (leaseTtlSeconds < 1L) {
            throw new IllegalArgumentException("leaseTtlSeconds must be >= 1");
        }
        if (maxIdempotencyKeyLength < 16) {
            throw new IllegalArgumentException("maxIdempotencyKeyLength must be >= 16");
        }
        if (maxCorrelationIdLength < 16) {
            throw new IllegalArgumentException("maxCorrelationIdLength must be >= 16");
        }
        Objects.requireNonNull(allowedActorRoles, "allowedActorRoles must not be null");
        if (allowedActorRoles.isEmpty()) {
            throw new IllegalArgumentException("allowedActorRoles must not be empty");
        }
        allowedActorRoles = Set.copyOf(allowedActorRoles);
    }

    public static DisbursementConcurrencyControlPolicy defaultPolicy() {
        return new DisbursementConcurrencyControlPolicy(
                16,
                2_000L,
                30L,
                128,
                128,
                Set.of("owner", "lending-ops", "disbursement-service")
        );
    }

    public boolean isRoleAllowed(String actorRole) {
        return actorRole != null && allowedActorRoles.contains(actorRole);
    }
}
