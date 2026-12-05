package com.loanmanagement.bnpl.application.command;

public record AssignBnplLimitCommand(
        String customerRef,
        String merchantId,
        long approvedLimitMinorUnits,
        String currency,
        int maxInstalments,
        boolean consentGranted
) {
}
