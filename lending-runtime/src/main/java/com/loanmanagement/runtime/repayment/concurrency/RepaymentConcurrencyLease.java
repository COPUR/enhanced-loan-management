package com.loanmanagement.runtime.repayment.concurrency;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant-scoped per-loan concurrency lease tracking the monotonic fencing token and expiry window.
 */
public record RepaymentConcurrencyLease(
        UUID id,
        UUID tenantId,
        UUID loanId,
        long fencingToken,
        String lockOwnerCorrelationId,
        Instant leaseAcquiredAt,
        Instant leaseExpiresAt,
        long version
) {
    public RepaymentConcurrencyLease {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        if (fencingToken < 1L) {
            throw new IllegalArgumentException("fencingToken must be >= 1");
        }
        if (lockOwnerCorrelationId == null || lockOwnerCorrelationId.isBlank()) {
            throw new IllegalArgumentException("lockOwnerCorrelationId must not be blank");
        }
        Objects.requireNonNull(leaseAcquiredAt, "leaseAcquiredAt must not be null");
        Objects.requireNonNull(leaseExpiresAt, "leaseExpiresAt must not be null");
        if (!leaseExpiresAt.isAfter(leaseAcquiredAt)) {
            throw new IllegalArgumentException("leaseExpiresAt must be strictly after leaseAcquiredAt");
        }
        if (version < 0L) {
            throw new IllegalArgumentException("version must be >= 0");
        }
    }
}
