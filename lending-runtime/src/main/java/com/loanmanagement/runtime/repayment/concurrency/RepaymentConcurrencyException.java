package com.loanmanagement.runtime.repayment.concurrency;

import java.util.Objects;
import java.util.UUID;

/**
 * Fail-closed domain exception raised when a concurrent loan repayment reconciliation request
 * violates optimistic locking, idempotency, balance conservation, bulkhead, timeout, or tenant policy.
 */
public class RepaymentConcurrencyException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final RepaymentConcurrencyConflictReason reason;
    private final UUID tenantId;
    private final UUID loanId;
    private final String idempotencyKey;
    private final long observedVersion;

    public RepaymentConcurrencyException(
            RepaymentConcurrencyConflictReason reason,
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

    public RepaymentConcurrencyConflictReason reason() {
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
