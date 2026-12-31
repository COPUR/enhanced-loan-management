package com.loanmanagement.runtime.origination.choreography;

/**
 * Receipt returned by every idempotent choreography command.
 */
public record LoanChoreographyReceipt(
        LoanChoreographyRecord record,
        LoanChoreographyTransitionEntry transitionEntry,
        LoanChoreographyOutboxEvent outboxEvent,
        boolean replayed
) {
}
