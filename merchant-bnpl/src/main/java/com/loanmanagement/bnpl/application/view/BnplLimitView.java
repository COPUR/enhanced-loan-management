package com.loanmanagement.bnpl.application.view;

import com.loanmanagement.bnpl.domain.model.BnplLimitStatus;

import java.time.Instant;

public record BnplLimitView(
        String limitId,
        String customerRef,
        String merchantId,
        long approvedLimitMinorUnits,
        long utilizedMinorUnits,
        long availableMinorUnits,
        String currency,
        int maxInstalments,
        BnplLimitStatus status,
        Instant assignedAtUtc
) {
}
