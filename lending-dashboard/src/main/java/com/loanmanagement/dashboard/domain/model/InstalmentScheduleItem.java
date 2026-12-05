package com.loanmanagement.dashboard.domain.model;

import java.time.LocalDate;
import java.util.Objects;

public record InstalmentScheduleItem(
        int instalmentNumber,
        LocalDate dueDate,
        double amountAed
) {
    public InstalmentScheduleItem {
        if (instalmentNumber < 1) {
            throw new IllegalArgumentException("instalmentNumber must be >= 1");
        }
        Objects.requireNonNull(dueDate, "dueDate must not be null");
        if (amountAed <= 0.0) {
            throw new IllegalArgumentException("amountAed must be positive");
        }
    }
}
