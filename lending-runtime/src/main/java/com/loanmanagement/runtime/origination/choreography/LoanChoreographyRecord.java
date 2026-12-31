package com.loanmanagement.runtime.origination.choreography;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Immutable snapshot of a tenant-scoped Loan Origination Choreography Control Record.
 */
public record LoanChoreographyRecord(
        UUID tenantId,
        UUID choreographyId,
        UUID customerId,
        String originationIdempotencyKey,
        String originationPayloadFingerprint,
        BigDecimal principalAmount,
        String currency,
        int termMonths,
        int creditScore,
        BigDecimal debtToIncomeRatio,
        BigDecimal totalScheduledRepayment,
        LoanChoreographyStatus status,
        String disbursementReference,
        String declineOrCompensationReason,
        long version,
        long lastSequenceNumber,
        String lastTransitionHash,
        Instant createdAt,
        Instant updatedAt
) {
}
