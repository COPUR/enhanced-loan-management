package com.loanmanagement.dashboard.application.view;

import com.loanmanagement.dashboard.domain.model.KpiStatus;

import java.time.Instant;

public record BusinessKpiCardView(
        String kpiId,
        String name,
        String formattedValue,
        String deltaLabel,
        String definition,
        String dataSource,
        String owner,
        String targetBand,
        KpiStatus status,
        Instant updatedAtUtc
) {
}
