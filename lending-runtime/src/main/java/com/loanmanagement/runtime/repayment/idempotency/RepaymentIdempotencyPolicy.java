package com.loanmanagement.runtime.repayment.idempotency;

import java.time.Duration;
import java.util.Objects;

/**
 * Twelve-Factor externalizable policy governing repayment idempotency retention TTL,
 * in-progress lease timeout, maximum replay count, and key length bounds.
 */
public record RepaymentIdempotencyPolicy(
        Duration retentionWindow,
        Duration inProgressLeaseTimeout,
        int maxReplayCount,
        int maxIdempotencyKeyLength
) {
    public RepaymentIdempotencyPolicy {
        Objects.requireNonNull(retentionWindow, "retentionWindow must not be null");
        Objects.requireNonNull(inProgressLeaseTimeout, "inProgressLeaseTimeout must not be null");
        if (retentionWindow.isZero() || retentionWindow.isNegative()) {
            throw new IllegalArgumentException("retentionWindow must be positive");
        }
        if (inProgressLeaseTimeout.isZero() || inProgressLeaseTimeout.isNegative()) {
            throw new IllegalArgumentException("inProgressLeaseTimeout must be positive");
        }
        if (inProgressLeaseTimeout.compareTo(retentionWindow) > 0) {
            throw new IllegalArgumentException("inProgressLeaseTimeout must not exceed retentionWindow");
        }
        if (maxReplayCount < 1) {
            throw new IllegalArgumentException("maxReplayCount must be >= 1");
        }
        if (maxIdempotencyKeyLength < 8 || maxIdempotencyKeyLength > 128) {
            throw new IllegalArgumentException("maxIdempotencyKeyLength must be between 8 and 128");
        }
    }

    public static RepaymentIdempotencyPolicy defaults() {
        return new RepaymentIdempotencyPolicy(
                Duration.ofHours(24),
                Duration.ofSeconds(30),
                100,
                128
        );
    }
}
