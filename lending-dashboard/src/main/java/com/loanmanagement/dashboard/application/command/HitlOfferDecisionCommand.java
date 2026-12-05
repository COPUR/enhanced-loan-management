package com.loanmanagement.dashboard.application.command;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.loanmanagement.dashboard.domain.model.HitlDecisionAction;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

@JsonIgnoreProperties(ignoreUnknown = false)
public record HitlOfferDecisionCommand(
        @NotNull HitlDecisionAction decision,
        @NotBlank @Size(min = 6, max = 64) String confirmationPhrase,
        @NotBlank @Size(min = 3, max = 64) String reviewerId,
        @NotNull Boolean kfsAcknowledged,
        @NotBlank @Size(min = 3, max = 280) String reason
) {
}
