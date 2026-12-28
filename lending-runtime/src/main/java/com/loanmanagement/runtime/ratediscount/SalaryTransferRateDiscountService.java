package com.loanmanagement.runtime.ratediscount;

import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Recalculates active loan interest rate margin upon verified salary transfer under RLS and @Version locking.
 */
public class SalaryTransferRateDiscountService {

    private static final int RATE_SCALE = 4;

    private final SalaryTransferRateDiscountStore store;
    private final Clock clock;

    public SalaryTransferRateDiscountService(SalaryTransferRateDiscountStore store) {
        this(store, Clock.systemUTC());
    }

    public SalaryTransferRateDiscountService(SalaryTransferRateDiscountStore store, Clock clock) {
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional
    public RateDiscountResult applySalaryTransferDiscount(
            UUID tenantId,
            UUID loanId,
            int consecutiveMonthlyDeposits,
            BigDecimal verifiedMonthlySalary,
            long expectedVersion
    ) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(verifiedMonthlySalary, "verifiedMonthlySalary must not be null");

        Optional<LoanRateLedgerRecord> optionalLoan = store.findLoan(tenantId, loanId);
        if (optionalLoan.isEmpty()) {
            if (store.existsLoanInAnyTenant(loanId)) {
                throw new SecurityException("Cross-tenant access denied for loan " + loanId);
            }
            throw new IllegalArgumentException("Loan not found: " + loanId);
        }

        LoanRateLedgerRecord current = optionalLoan.get();

        if (consecutiveMonthlyDeposits < current.minConsecutiveSalaryDeposits()) {
            throw new IllegalArgumentException(
                    "Insufficient salary deposit frequency: required "
                            + current.minConsecutiveSalaryDeposits()
                            + ", observed " + consecutiveMonthlyDeposits
            );
        }

        if (verifiedMonthlySalary.compareTo(current.minMonthlySalaryThreshold()) < 0) {
            throw new IllegalArgumentException(
                    "Verified monthly salary is below minimum threshold: required "
                            + current.minMonthlySalaryThreshold()
                            + ", observed " + verifiedMonthlySalary
            );
        }

        BigDecimal previousRate = current.annualInterestRate().setScale(RATE_SCALE, RoundingMode.HALF_EVEN);
        BigDecimal floorRate = current.floorInterestRate().setScale(RATE_SCALE, RoundingMode.HALF_EVEN);
        BigDecimal candidateRate = previousRate.subtract(current.eligibleMarginDiscount())
                .setScale(RATE_SCALE, RoundingMode.HALF_EVEN);
        BigDecimal newRate = candidateRate.compareTo(floorRate) < 0 ? floorRate : candidateRate;
        BigDecimal appliedDiscount = previousRate.subtract(newRate).setScale(RATE_SCALE, RoundingMode.HALF_EVEN);
        long nextVersion = current.version() + 1L;

        LoanRateLedgerRecord updated = new LoanRateLedgerRecord(
                current.tenantId(),
                current.loanId(),
                newRate,
                current.floorInterestRate(),
                current.minConsecutiveSalaryDeposits(),
                current.minMonthlySalaryThreshold(),
                current.eligibleMarginDiscount(),
                nextVersion
        );

        Instant now = Instant.now(clock);
        String payload = String.format(
                "{\"tenantId\":\"%s\",\"loanId\":\"%s\",\"previousRate\":\"%s\",\"appliedDiscount\":\"%s\",\"newRate\":\"%s\",\"version\":%d}",
                tenantId,
                loanId,
                previousRate.toPlainString(),
                appliedDiscount.toPlainString(),
                newRate.toPlainString(),
                nextVersion
        );

        RateDiscountOutboxEvent outboxEvent = new RateDiscountOutboxEvent(
                UUID.randomUUID(),
                tenantId,
                loanId,
                RateDiscountOutboxEvent.EVENT_TYPE,
                payload,
                now
        );

        LoanRateLedgerRecord saved = store.saveLoanAndOutboxAtomically(updated, expectedVersion, outboxEvent);

        return new RateDiscountResult(
                saved.tenantId(),
                saved.loanId(),
                previousRate,
                appliedDiscount,
                saved.annualInterestRate(),
                saved.version(),
                outboxEvent
        );
    }
}
