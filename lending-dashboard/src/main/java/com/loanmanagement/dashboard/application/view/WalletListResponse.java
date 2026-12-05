package com.loanmanagement.dashboard.application.view;

import java.util.List;

public record WalletListResponse(
        List<WalletSummaryView> items,
        int totalCount,
        boolean dryRun
) {
}
