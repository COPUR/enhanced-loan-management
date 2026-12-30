package com.loanmanagement.runtime.disbursement.validation;

import java.time.LocalDate;

/**
 * Unvalidated raw wire/API command for a loan disbursement request.
 * Intentionally permits raw strings and null fields so {@link DisbursementInputValidator}
 * can collect all field-level violations deterministically and fail closed.
 */
public record RawDisbursementCommand(
        String tenantId,
        String loanId,
        String idempotencyKey,
        String principalAmount,
        String currency,
        String beneficiaryIban,
        String actorRole,
        String correlationId,
        LocalDate requestedValueDate,
        Long expectedVersion
) {
}
