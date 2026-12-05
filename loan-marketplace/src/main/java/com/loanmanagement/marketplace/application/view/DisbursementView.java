package com.loanmanagement.marketplace.application.view;

import com.loanmanagement.marketplace.domain.model.DisbursementStatus;

import java.time.Instant;

public record DisbursementView(
        String disbursementId,
        String requestId,
        String offerId,
        String bankCode,
        String walletId,
        long amountMinorUnits,
        String currency,
        String bankChannelRef,
        DisbursementStatus status,
        String outboxEventId,
        Instant occurredAtUtc
) {
}
