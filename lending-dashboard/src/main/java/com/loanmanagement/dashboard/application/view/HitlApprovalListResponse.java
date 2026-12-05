package com.loanmanagement.dashboard.application.view;

import java.util.List;

public record HitlApprovalListResponse(
        List<HitlOfferApprovalView> items,
        int totalCount,
        boolean dryRun
) {
}
