package com.loanmanagement.marketplace.application.view;

import java.time.Instant;

public record ExpirySweepView(
        int expiredSessionsCount,
        int expiredOffersCount,
        Instant sweptAtUtc
) {
}
