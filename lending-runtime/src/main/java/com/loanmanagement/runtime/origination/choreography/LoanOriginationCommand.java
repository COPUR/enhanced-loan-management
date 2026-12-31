package com.loanmanagement.runtime.origination.choreography;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Command to initiate a tenant-scoped loan origination choreography Control Record.
 */
public record LoanOriginationCommand(
        UUID tenantId,
        UUID customerId,
        String idempotencyKey,
        BigDecimal principalAmount,
        String currency,
        int termMonths,
        int creditScore,
        BigDecimal monthlyIncome,
        BigDecimal existingMonthlyDebt,
        String actorRole,
        String correlationId
) {
}
