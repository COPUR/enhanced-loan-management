package com.loanmanagement.bnpl.application.view;

import com.loanmanagement.bnpl.domain.model.BnplInstalmentStatus;

import java.time.Instant;
import java.time.LocalDate;

public record BnplInstalmentView(
        int instalmentNumber,
        LocalDate dueDate,
        long amountMinorUnits,
        BnplInstalmentStatus status,
        int retryAttempt,
        String collectionRef,
        String lastFailureReason,
        Instant nextRetryAtUtc
) {
    public BnplInstalmentView(
            int instalmentNumber,
            LocalDate dueDate,
            long amountMinorUnits,
            BnplInstalmentStatus status,
            int retryAttempt) {
        this(instalmentNumber, dueDate, amountMinorUnits, status, retryAttempt, null, null, null);
    }
}
