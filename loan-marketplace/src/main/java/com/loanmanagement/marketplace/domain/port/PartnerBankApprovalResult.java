package com.loanmanagement.marketplace.domain.port;

import java.time.Instant;

public record PartnerBankApprovalResult(
        String bankChannelRef,
        Instant approvedAtUtc
) {
}
