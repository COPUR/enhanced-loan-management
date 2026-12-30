package com.loanmanagement.runtime.repayment.recovery;

import java.time.Duration;
import java.util.Objects;

/**
 * Twelve-Factor externalizable retry, exponential backoff, and circuit-breaker policy for
 * loan repayment schedule reconciliation recovery.
 */
public record RepaymentRecoveryPolicy(
        int maxAttempts,
        Duration initialBackoff,
        Duration maxBackoff,
        int circuitBreakerFailureThreshold,
        Duration circuitOpenDuration
) {
    public RepaymentRecoveryPolicy {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1");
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
            throw new IllegalArgumentException("circuitBreakerFailureThreshold must be >= 1");
        }
        Objects.requireNonNull(circuitOpenDuration, "circuitOpenDuration must not be null");
        if (circuitOpenDuration.isZero() || circuitOpenDuration.isNegative()) {
            throw new IllegalArgumentException("circuitOpenDuration must be positive");
        }
    }

    public static RepaymentRecoveryPolicy defaults() {
        return new RepaymentRecoveryPolicy(
                3,
                Duration.ofMillis(100),
                Duration.ofMillis(1000),
                3,
                Duration.ofSeconds(30)
        );
    }

    public Duration backoffForAttempt(int attemptNumber) {
        if (attemptNumber <= 0) {
            return Duration.ZERO;
        }
        long baseMillis = initialBackoff.toMillis();
        long capMillis = maxBackoff.toMillis();
        if (baseMillis == 0L) {
            return Duration.ZERO;
        }
        int shift = Math.min(attemptNumber - 1, 30);
        long multiplier = 1L << shift;
        long computed;
        try {
            computed = Math.multiplyExact(baseMillis, multiplier);
        } catch (ArithmeticException ex) {
            computed = capMillis;
        }
        return Duration.ofMillis(Math.min(computed, capMillis));
    }
}
