package com.loanmanagement.runtime.repayment;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant-scoped loan repayment ledger and schedule state protected by optimistic locking.
 */
public record LoanRepaymentLedgerRecord(
        UUID tenantId,
        UUID loanId,
        BigDecimal originalPrincipal,
        BigDecimal remainingPrincipal,
        BigDecimal accruedInterest,
        String currency,
        RepaymentScheduleStatus status,
        List<ScheduleInstallmentRecord> installments,
        long version
) {
    public LoanRepaymentLedgerRecord {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(originalPrincipal, "originalPrincipal must not be null");
        Objects.requireNonNull(remainingPrincipal, "remainingPrincipal must not be null");
        Objects.requireNonNull(accruedInterest, "accruedInterest must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(status, "status must not be null");
        installments = List.copyOf(Objects.requireNonNull(installments, "installments must not be null"));
    }
}
