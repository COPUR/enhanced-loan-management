package com.loanmanagement.bnpl.application.view;

import com.loanmanagement.bnpl.domain.model.BnplInstalmentStatus;

import java.time.LocalDate;

public record BnplInstalmentView(
        int instalmentNumber,
        LocalDate dueDate,
        long amountMinorUnits,
        BnplInstalmentStatus status,
        int retryAttempt
) {
}
