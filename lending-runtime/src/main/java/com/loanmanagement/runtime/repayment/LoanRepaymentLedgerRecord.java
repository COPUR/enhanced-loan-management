package com.loanmanagement.runtime.repayment;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable loan repayment ledger snapshot with version for optimistic locking.
 */
public record LoanRepaymentLedgerRecord(
        UUID tenantId,
        UUID loanId,
        String currency,
        BigDecimal originalPrincipal,
        BigDecimal remainingPrincipal,
        BigDecimal totalInterestAccrued,
        BigDecimal totalInterestPaid,
        BigDecimal totalPrincipalPaid,
        RepaymentScheduleStatus status,
        long version,
        List<ScheduleInstallmentRecord> installments,
        Instant updatedAt) {

    public LoanRepaymentLedgerRecord {
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(loanId, "loanId is required");
        if (currency == null || currency.isBlank()) {
            throw new IllegalArgumentException("currency must be non-blank");
        }
        Objects.requireNonNull(originalPrincipal, "originalPrincipal is required");
        if (originalPrincipal.signum() <= 0) {
            throw new IllegalArgumentException("originalPrincipal must be strictly positive");
        }
        Objects.requireNonNull(remainingPrincipal, "remainingPrincipal is required");
        Objects.requireNonNull(totalInterestAccrued, "totalInterestAccrued is required");
        Objects.requireNonNull(totalInterestPaid, "totalInterestPaid is required");
        Objects.requireNonNull(totalPrincipalPaid, "totalPrincipalPaid is required");
        Objects.requireNonNull(status, "status is required");
        if (version < 0) {
            throw new IllegalArgumentException("version must be non-negative");
        }
        Objects.requireNonNull(installments, "installments is required");
        installments = List.copyOf(installments);
        Objects.requireNonNull(updatedAt, "updatedAt is required");

        originalPrincipal = originalPrincipal.setScale(2, RoundingMode.HALF_EVEN);
        remainingPrincipal = remainingPrincipal.setScale(2, RoundingMode.HALF_EVEN);
        totalInterestAccrued = totalInterestAccrued.setScale(2, RoundingMode.HALF_EVEN);
        totalInterestPaid = totalInterestPaid.setScale(2, RoundingMode.HALF_EVEN);
        totalPrincipalPaid = totalPrincipalPaid.setScale(2, RoundingMode.HALF_EVEN);
    }

    public BigDecimal scheduledRemainingPrincipal() {
        return installments.stream()
                .map(ScheduleInstallmentRecord::remainingPrincipal)
                .reduce(BigDecimal.ZERO.setScale(2, RoundingMode.HALF_EVEN), BigDecimal::add)
                .setScale(2, RoundingMode.HALF_EVEN);
    }

    public BigDecimal scheduledRemainingInterest() {
        return installments.stream()
                .map(ScheduleInstallmentRecord::remainingInterest)
                .reduce(BigDecimal.ZERO.setScale(2, RoundingMode.HALF_EVEN), BigDecimal::add)
                .setScale(2, RoundingMode.HALF_EVEN);
    }

    public BigDecimal totalPayoffRemaining() {
        return scheduledRemainingPrincipal()
                .add(scheduledRemainingInterest())
                .setScale(2, RoundingMode.HALF_EVEN);
    }
}
