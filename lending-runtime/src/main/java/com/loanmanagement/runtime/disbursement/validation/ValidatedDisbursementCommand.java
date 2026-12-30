package com.loanmanagement.runtime.disbursement.validation;

import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditRequest;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/**
 * Canonical, normalized, type-safe loan disbursement command produced exclusively
 * after passing {@link DisbursementInputValidator}.
 */
public record ValidatedDisbursementCommand(
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        BigDecimal principalAmount,
        String currency,
        String beneficiaryIban,
        String actorRole,
        String correlationId,
        LocalDate requestedValueDate,
        long expectedVersion,
        String commandFingerprint
) {
    public ValidatedDisbursementCommand {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(principalAmount, "principalAmount must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(beneficiaryIban, "beneficiaryIban must not be null");
        Objects.requireNonNull(actorRole, "actorRole must not be null");
        Objects.requireNonNull(correlationId, "correlationId must not be null");
        Objects.requireNonNull(requestedValueDate, "requestedValueDate must not be null");
        Objects.requireNonNull(commandFingerprint, "commandFingerprint must not be null");
    }

    public DisbursementAuditRequest toAuditRequest() {
        return new DisbursementAuditRequest(
                tenantId,
                loanId,
                idempotencyKey,
                principalAmount,
                currency,
                actorRole,
                correlationId,
                expectedVersion
        );
    }
}
