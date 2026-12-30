package com.loanmanagement.runtime.repayment.validation;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/**
 * Canonical validated loan repayment command ready for atomic reconciliation and audit execution.
 */
public record ValidatedRepaymentCommand(
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        BigDecimal paymentAmount,
        BigDecimal expectedPrincipalPortion,
        BigDecimal expectedInterestPortion,
        String currency,
        String paymentChannel,
        String actorRole,
        String correlationId,
        LocalDate paymentValueDate,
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
        Objects.requireNonNull(actorRole, "actorRole must not be null");
        Objects.requireNonNull(correlationId, "correlationId must not be null");
        Objects.requireNonNull(paymentValueDate, "paymentValueDate must not be null");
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
