package com.loanmanagement.bnpl.application.command;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record AssignBnplLimitCommand(
        @NotBlank @Size(min = 3) String customerRef,
        @NotBlank @Size(min = 3) String merchantId,
        @Min(1000) long approvedLimitMinorUnits,
        @NotBlank @Pattern(regexp = "^[A-Z]{3}$") String currency,
        @Min(2) @Max(12) int maxInstalments,
        boolean consentGranted
) {
}
