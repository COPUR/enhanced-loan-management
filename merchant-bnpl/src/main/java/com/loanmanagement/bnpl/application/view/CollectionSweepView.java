package com.loanmanagement.bnpl.application.view;

import java.time.LocalDate;

public record CollectionSweepView(
        LocalDate asOfDate,
        int dueEvaluatedCount,
        int collectedCount,
        int failedCount,
        long collectedMinorUnits
) {
}
