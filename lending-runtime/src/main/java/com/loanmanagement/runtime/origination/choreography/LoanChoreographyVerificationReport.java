package com.loanmanagement.runtime.origination.choreography;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Verification report for choreography hash-chain integrity and principal conservation.
 */
public record LoanChoreographyVerificationReport(
        UUID tenantId,
        UUID choreographyId,
        LoanChoreographyStatus currentStatus,
        int transitionCount,
        boolean chainIntact,
        boolean principalConserved,
        BigDecimal variance,
        String summary
) {
}
