package com.loanmanagement.runtime.repayment.validation;

import java.time.LocalDate;

/**
 * Unvalidated boundary command for loan repayment schedule reconciliation and allocation.
 */
public record RawRepaymentCommand(
        String tenantId,
        String loanId,
        String idempotencyKey,
        String paymentAmount,
        String expectedPrincipalPortion,
        String expectedInterestPortion,
        String currency,
        String paymentChannel,
        String actorRole,
        String correlationId,
        LocalDate paymentValueDate,
        Long expectedVersion
) {
}
