package com.loanmanagement.runtime.repayment.concurrency;

import java.time.Duration;
import java.util.Objects;

/**
 * Externalizable twelve-factor concurrency policy for loan repayment reconciliation.
 */
public record RepaymentConcurrencyPolicy(
        ConcurrencyMode mode,
        int maxVersionRetries,
        Duration lockTimeout
) {

    public RepaymentConcurrencyPolicy {
        Objects.requireNonNull(mode, "mode must not be null");
        if (maxVersionRetries < 0 || maxVersionRetries > 20) {
            throw new IllegalArgumentException("maxVersionRetries must be between 0 and 20");
        }
        Objects.requireNonNull(lockTimeout, "lockTimeout must not be null");
        if (lockTimeout.isNegative() || lockTimeout.isZero()) {
            throw new IllegalArgumentException("lockTimeout must be strictly positive");
        }
    }

    public static RepaymentConcurrencyPolicy defaults() {
        return new RepaymentConcurrencyPolicy(ConcurrencyMode.SERIALIZED_RETRY, 3, Duration.ofSeconds(5));
    }
}
