package com.loanmanagement.runtime.repayment.validation;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/**
 * Canonical, validated loan repayment reconciliation command ready for single-domain execution.
 */
public record ValidatedRepaymentCommand(
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        BigDecimal paymentAmount,
        String currency,
        String paymentChannel,
        String payerReference,
        String actorRole,
        String correlationId,
        LocalDate valueDate,
        long expectedVersion,
        String commandFingerprint
) {
    public ValidatedRepaymentCommand {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(paymentAmount, "paymentAmount must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(paymentChannel, "paymentChannel must not be null");
        Objects.requireNonNull(payerReference, "payerReference must not be null");
        Objects.requireNonNull(actorRole, "actorRole must not be null");
        Objects.requireNonNull(correlationId, "correlationId must not be null");
        Objects.requireNonNull(valueDate, "valueDate must not be null");
        Objects.requireNonNull(commandFingerprint, "commandFingerprint must not be null");
    }

    public RepaymentAuditRequest toAuditRequest() {
        return new RepaymentAuditRequest(
                tenantId,
                loanId,
                idempotencyKey,
                paymentAmount,
                currency,
                actorRole,
                correlationId,
                expectedVersion
        );
    }
}
