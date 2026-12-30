package com.loanmanagement.runtime.disbursement.audit;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Auditable receipt returned for an executed or idempotently replayed loan disbursement.
 */
public record DisbursementAuditReceipt(
        UUID disbursementId,
        UUID tenantId,
        UUID loanId,
        String idempotencyKey,
        BigDecimal principalAmount,
        String currency,
        long newVersion,
        boolean replayed,
        DisbursementAuditEntry auditEntry,
        DisbursementAuditOutboxEvent outboxEvent
) {
    public DisbursementAuditReceipt {
        Objects.requireNonNull(disbursementId, "disbursementId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(principalAmount, "principalAmount must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(auditEntry, "auditEntry must not be null");
        Objects.requireNonNull(outboxEvent, "outboxEvent must not be null");
    }

    public DisbursementAuditReceipt asReplayed(
            long latestVersion,
            DisbursementAuditEntry replayAuditEntry,
            DisbursementAuditOutboxEvent replayOutboxEvent
    ) {
        return new DisbursementAuditReceipt(
                disbursementId,
                tenantId,
                loanId,
                idempotencyKey,
                principalAmount,
                currency,
                latestVersion,
                true,
                replayAuditEntry,
                replayOutboxEvent
        );
    }
}
