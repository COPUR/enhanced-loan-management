package com.loanmanagement.dashboard.application.view;

import com.loanmanagement.dashboard.domain.model.EnvironmentMode;
import com.loanmanagement.dashboard.domain.model.HealthStatus;

import java.time.Instant;

public record LendingMetricsView(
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
        JobOutcomesView jobOutcomes,
        Instant measuredAtUtc
) {
}
