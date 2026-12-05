package com.loanmanagement.marketplace.application.command;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

@JsonDeserialize(using = StrictCommandDeserializers.AcceptOfferDeserializer.class)
public record AcceptOfferCommand(
        boolean humanApproved,
        @NotBlank @Size(min = 2) String approverRef
) {
}
