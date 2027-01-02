package com.loanmanagement.runtime.repayment.validation;

import java.time.LocalDate;

/**
 * Unvalidated external/ingress loan repayment reconciliation command carrying raw String and date
 * fields prior to fail-closed validation.
 */
public record RawRepaymentCommand(
        String tenantId,
        String loanId,
        String idempotencyKey,
        String paymentAmount,
        String currency,
        String paymentChannel,
        String payerReference,
        String actorRole,
        String correlationId,
        LocalDate valueDate,
        Long expectedVersion
) {
}
