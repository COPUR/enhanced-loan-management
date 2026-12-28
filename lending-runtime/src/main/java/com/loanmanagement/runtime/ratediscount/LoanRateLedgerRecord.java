package com.loanmanagement.runtime.ratediscount;

import jakarta.persistence.Version;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Tenant-scoped loan interest rate ledger record protected by optimistic locking (@Version).
 */
public record LoanRateLedgerRecord(
        UUID tenantId,
        UUID loanId,
        BigDecimal annualInterestRate,
        BigDecimal floorInterestRate,
        int minConsecutiveSalaryDeposits,
        BigDecimal minMonthlySalaryThreshold,
        BigDecimal eligibleMarginDiscount,
        @Version long version
) {
    public LoanRateLedgerRecord {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(annualInterestRate, "annualInterestRate must not be null");
        Objects.requireNonNull(floorInterestRate, "floorInterestRate must not be null");
        Objects.requireNonNull(minMonthlySalaryThreshold, "minMonthlySalaryThreshold must not be null");
        Objects.requireNonNull(eligibleMarginDiscount, "eligibleMarginDiscount must not be null");
        if (minConsecutiveSalaryDeposits < 1) {
            throw new IllegalArgumentException("minConsecutiveSalaryDeposits must be >= 1");
        }
        if (version < 0L) {
            throw new IllegalArgumentException("version must be >= 0");
        }
    }
}
