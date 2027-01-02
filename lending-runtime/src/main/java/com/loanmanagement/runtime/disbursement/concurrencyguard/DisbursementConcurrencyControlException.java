package com.loanmanagement.runtime.disbursement.concurrencyguard;

import java.util.Objects;
import java.util.UUID;

/**
 * Fail-closed domain exception raised when a concurrent loan disbursement request violates
 * lease, fencing-token, idempotency, optimistic version, bulkhead, or tenant-isolation guards.
 */
public final class DisbursementConcurrencyControlException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final DisbursementConcurrencyViolationReason reason;
    private final UUID tenantId;
    private final UUID loanId;
    private final String idempotencyKey;
    private final long observedVersion;
    private final long observedFencingToken;

    public DisbursementConcurrencyControlException(
            DisbursementConcurrencyViolationReason reason,
            UUID tenantId,
            UUID loanId,
            String idempotencyKey,
            long observedVersion,
            long observedFencingToken,
            String message
    ) {
        super(Objects.requireNonNull(message, "message must not be null"));
        this.reason = Objects.requireNonNull(reason, "reason must not be null");
        this.tenantId = Objects.requireNonNull(tenantId, "tenantId must not be null");
        this.loanId = Objects.requireNonNull(loanId, "loanId must not be null");
        this.idempotencyKey = Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        this.observedVersion = observedVersion;
        this.observedFencingToken = observedFencingToken;
    }

    public DisbursementConcurrencyViolationReason reason() {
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

    public long observedFencingToken() {
        return observedFencingToken;
    }
}
