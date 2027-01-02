package com.loanmanagement.runtime.disbursement.concurrencyguard;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant-scoped fencing-token lease record guaranteeing single active ownership per loan.
 */
public record DisbursementLeaseRecord(
        UUID leaseId,
        UUID tenantId,
        UUID loanId,
        long fencingToken,
        String ownerCorrelationId,
        Instant acquiredAt,
        Instant expiresAt,
        DisbursementLeaseState state,
        long version
) {
    public DisbursementLeaseRecord {
        Objects.requireNonNull(leaseId, "leaseId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        if (fencingToken < 1L) {
            throw new IllegalArgumentException("fencingToken must be >= 1");
        }
        if (ownerCorrelationId == null || ownerCorrelationId.isBlank()) {
            throw new IllegalArgumentException("ownerCorrelationId must not be blank");
        }
        Objects.requireNonNull(acquiredAt, "acquiredAt must not be null");
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");
        if (!expiresAt.isAfter(acquiredAt)) {
            throw new IllegalArgumentException("expiresAt must be strictly after acquiredAt");
        }
        Objects.requireNonNull(state, "state must not be null");
        if (version < 0L) {
            throw new IllegalArgumentException("version must be >= 0");
        }
    }

    public boolean isExpiredAt(Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        return !now.isBefore(expiresAt);
    }
}
