package com.loanmanagement.runtime.repayment.audit;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant-scoped loan repayment ledger snapshot with schedule installments, optimistic lock version,
 * and audit hash-chain head pointer.
 */
public record RepaymentAuditLedgerState(
        UUID tenantId,
        UUID loanId,
        String currency,
        BigDecimal originalPrincipal,
        BigDecimal remainingPrincipal,
        BigDecimal totalInterestAccrued,
        BigDecimal totalPrincipalPaid,
        BigDecimal totalInterestPaid,
        RepaymentLedgerStatus status,
        long version,
        long lastAuditSequence,
        String lastAuditHash,
        List<RepaymentScheduleInstallment> installments
) {
    private static final int SCALE = 2;
    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(SCALE, RoundingMode.HALF_EVEN);

    public RepaymentAuditLedgerState {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(originalPrincipal, "originalPrincipal must not be null");
        Objects.requireNonNull(remainingPrincipal, "remainingPrincipal must not be null");
        Objects.requireNonNull(totalInterestAccrued, "totalInterestAccrued must not be null");
        Objects.requireNonNull(totalPrincipalPaid, "totalPrincipalPaid must not be null");
        Objects.requireNonNull(totalInterestPaid, "totalInterestPaid must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(lastAuditHash, "lastAuditHash must not be null");
        Objects.requireNonNull(installments, "installments must not be null");

        originalPrincipal = originalPrincipal.setScale(SCALE, RoundingMode.HALF_EVEN);
        remainingPrincipal = remainingPrincipal.setScale(SCALE, RoundingMode.HALF_EVEN);
        totalInterestAccrued = totalInterestAccrued.setScale(SCALE, RoundingMode.HALF_EVEN);
        totalPrincipalPaid = totalPrincipalPaid.setScale(SCALE, RoundingMode.HALF_EVEN);
        totalInterestPaid = totalInterestPaid.setScale(SCALE, RoundingMode.HALF_EVEN);
        installments = installments.stream()
                .sorted(Comparator.comparingInt(RepaymentScheduleInstallment::installmentNumber))
                .toList();
    }

    public BigDecimal remainingInterestTotal() {
        return installments.stream()
                .map(RepaymentScheduleInstallment::remainingInterest)
                .reduce(ZERO, BigDecimal::add)
                .setScale(SCALE, RoundingMode.HALF_EVEN);
    }

    public BigDecimal totalPayoffRemaining() {
        return remainingPrincipal.add(remainingInterestTotal()).setScale(SCALE, RoundingMode.HALF_EVEN);
    }
}
