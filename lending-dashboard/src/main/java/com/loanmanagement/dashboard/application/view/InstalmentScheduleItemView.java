package com.loanmanagement.dashboard.application.view;

import java.time.LocalDate;

public record InstalmentScheduleItemView(
        int instalmentNumber,
        LocalDate dueDate,
        double amountAed
) {
}
