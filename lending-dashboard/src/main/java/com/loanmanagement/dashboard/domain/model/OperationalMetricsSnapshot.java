package com.loanmanagement.dashboard.domain.model;

import java.time.Instant;
import java.util.Objects;

public record OperationalMetricsSnapshot(
        String serviceName,
        EnvironmentMode environmentMode,
        boolean dryRun,
        HealthStatus status,
        double availabilityPct,
        double latencyP95Ms,
        double latencyP99Ms,
        double underwritingLatencyP95Ms,
        double errorRatePct,
        int outboxDepth,
        int deadLetterCount,
        int completedJobsCount,
        int failedJobsCount,
        int dryRunJobsCount,
        Instant measuredAtUtc
) {
    public OperationalMetricsSnapshot {
        Objects.requireNonNull(serviceName, "serviceName must not be null");
        Objects.requireNonNull(environmentMode, "environmentMode must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(measuredAtUtc, "measuredAtUtc must not be null");
    }
}
