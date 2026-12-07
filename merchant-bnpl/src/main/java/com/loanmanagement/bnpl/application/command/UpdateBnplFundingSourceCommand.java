package com.loanmanagement.bnpl.application.command;

import com.loanmanagement.bnpl.domain.model.BnplFundingRail;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public record UpdateBnplFundingSourceCommand(
        @NotNull BnplFundingRail fundingRail,
        @NotBlank String fundingRef
) {
}
