package com.loanmanagement.bnpl.application.command;

import java.time.LocalDate;

public record RunDueCollectionsCommand(
        LocalDate asOfDate
) {
}
