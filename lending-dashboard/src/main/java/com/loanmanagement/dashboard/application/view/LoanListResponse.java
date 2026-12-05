package com.loanmanagement.dashboard.application.view;

import java.util.List;

public record LoanListResponse(
        List<LoanSummaryView> items,
        int totalCount,
        boolean dryRun
) {
}
