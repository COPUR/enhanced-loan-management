package com.loanmanagement.bnpl.application.command;

import com.loanmanagement.bnpl.domain.model.BnplFundingRail;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;

public record CreateBnplPurchaseCommand(
        @NotBlank @Size(min = 3) String limitId,
        @NotBlank @Size(min = 3) String orderId,
        @Min(100) long amountMinorUnits,
        @NotBlank @Pattern(regexp = "^[A-Z]{3}$") String currency,
        @Min(2) @Max(12) int instalmentsCount,
        @NotNull BnplFundingRail fundingRail,
        @NotBlank @Size(min = 3) String fundingRef,
        @NotNull LocalDate purchaseDate
) {
}
