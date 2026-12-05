package com.loanmanagement.marketplace.application.command;

public record AcceptOfferCommand(
        boolean humanApproved,
        String approverRef
) {
}
