package com.loanmanagement.runtime.disbursement.concurrency;

import java.util.Objects;
import java.util.UUID;

/**
 * Fail-closed domain exception raised when a concurrent disbursement violates
 * idempotency payload parity, optimistic lock version, single-payout invariant,
 * tenant isolation, lock acquisition timeout, or tenant bulkhead quota.
 */
public class DisbursementConcurrencyException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final ConcurrencyConflictReason reason;
    private final UUID tenantId;
    private final UUID loanId;
    private final String idempotencyKey;
    private final long observedVersion;

    public DisbursementConcurrencyException(
            ConcurrencyConflictReason reason,
            UUID tenantId,
            UUID loanId,
            String idempotencyKey,
            long observedVersion,
            String message
    ) {
        super(Objects.requireNonNull(message, "message must not be null"));
        this.reason = Objects.requireNonNull(reason, "reason must not be null");
        this.tenantId = Objects.requireNonNull(tenantId, "tenantId must not be null");
        this.loanId = Objects.requireNonNull(loanId, "loanId must not be null");
        this.idempotencyKey = Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        this.observedVersion = observedVersion;
    }

    public ConcurrencyConflictReason reason() {
        return reason;
    }

    public UUID tenantId() {
        return tenantId;
    }

    public UUID loanId() {
        return loanId;
    }

    public String idempotencyKey() {
        return idempotencyKey;
    }

    public long observedVersion() {
        return observedVersion;
    }
}
