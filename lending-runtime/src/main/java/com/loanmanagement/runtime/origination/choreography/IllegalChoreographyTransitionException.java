package com.loanmanagement.runtime.origination.choreography;

/**
 * Fail-closed exception when a choreography command attempts an illegal BIAN state transition.
 */
public final class IllegalChoreographyTransitionException extends RuntimeException {
    private static final long serialVersionUID = 1L;
    private final LoanChoreographyStatus fromStatus;
    private final LoanChoreographyStatus targetStatus;

    public IllegalChoreographyTransitionException(
            LoanChoreographyStatus fromStatus,
            LoanChoreographyStatus targetStatus,
            String message
    ) {
        super(message);
        this.fromStatus = fromStatus;
        this.targetStatus = targetStatus;
    }

    public LoanChoreographyStatus fromStatus() {
        return fromStatus;
    }

    public LoanChoreographyStatus targetStatus() {
        return targetStatus;
    }
}
