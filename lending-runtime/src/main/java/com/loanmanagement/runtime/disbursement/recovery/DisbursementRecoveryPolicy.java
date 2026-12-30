package com.loanmanagement.runtime.disbursement.recovery;

import java.time.Duration;
import java.util.Objects;

/**
 * Externalizable bounded retry, exponential backoff, and per-tenant circuit breaker policy
 * for loan disbursement recovery.
 */
public record DisbursementRecoveryPolicy(
        int maxAttempts,
        Duration initialBackoff,
        Duration maxBackoff,
        int circuitBreakerFailureThreshold,
        Duration circuitOpenDuration
) {
    public DisbursementRecoveryPolicy {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be at least 1");
        }
        Objects.requireNonNull(initialBackoff, "initialBackoff must not be null");
        Objects.requireNonNull(maxBackoff, "maxBackoff must not be null");
        if (initialBackoff.isNegative()) {
            throw new IllegalArgumentException("initialBackoff must not be negative");
        }
        if (maxBackoff.compareTo(initialBackoff) < 0) {
            throw new IllegalArgumentException("maxBackoff must be >= initialBackoff");
        }
        if (circuitBreakerFailureThreshold < 1) {
            throw new IllegalArgumentException("circuitBreakerFailureThreshold must be at least 1");
        }
        Objects.requireNonNull(circuitOpenDuration, "circuitOpenDuration must not be null");
        if (circuitOpenDuration.isZero() || circuitOpenDuration.isNegative()) {
            throw new IllegalArgumentException("circuitOpenDuration must be positive");
        }
    }

    public static DisbursementRecoveryPolicy defaults() {
        return new DisbursementRecoveryPolicy(
                3,
                Duration.ofMillis(100),
                Duration.ofMillis(1000),
                3,
                Duration.ofSeconds(30)
        );
    }

    public Duration backoffForAttempt(int attemptNumber) {
        if (attemptNumber <= 0 || initialBackoff.isZero()) {
            return Duration.ZERO;
        }
        long baseMillis = initialBackoff.toMillis();
        long maxMillis = maxBackoff.toMillis();
        long current = baseMillis;
        for (int i = 1; i < attemptNumber; i++) {
            if (current >= maxMillis || current > maxMillis / 2) {
                return Duration.ofMillis(maxMillis);
            }
            current *= 2L;
        }
        return Duration.ofMillis(Math.min(current, maxMillis));
    }
}
