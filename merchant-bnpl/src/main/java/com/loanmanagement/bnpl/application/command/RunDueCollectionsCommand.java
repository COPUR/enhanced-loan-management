package com.loanmanagement.bnpl.application.command;

import jakarta.validation.constraints.NotNull;

import java.time.LocalDate;

public record RunDueCollectionsCommand(
        @NotNull LocalDate asOfDate
) {
}
