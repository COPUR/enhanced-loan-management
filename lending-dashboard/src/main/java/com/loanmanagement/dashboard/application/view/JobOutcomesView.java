package com.loanmanagement.dashboard.application.view;

public record JobOutcomesView(
        int completedCount,
        int failedCount,
        int dryRunCount
) {
}
