package com.loanmanagement.marketplace.application.command;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

@JsonDeserialize(using = StrictCommandDeserializers.CreateOfferRequestDeserializer.class)
public record CreateOfferRequestCommand(
        @NotBlank @Size(min = 3) String customerRef,
        @NotBlank @Size(min = 3) String walletId,
        @Min(10_000L) long requestedAmountMinorUnits,
        @NotNull @Pattern(regexp = "^[A-Z]{3}$") String currency,
        @Min(3) @Max(36) int termMonths,
        boolean consentGranted,
        boolean dryRun
) {
}
