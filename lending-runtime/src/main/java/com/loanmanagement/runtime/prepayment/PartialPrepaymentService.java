package com.loanmanagement.runtime.prepayment;

import jakarta.persistence.OptimisticLockException;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * ELMS-139: Partial loan prepayment & remaining instalment re-amortization service.
 * Enforces exact BigDecimal arithmetic, tenant isolation, @Version optimistic locking,
 * and atomic outbox emission of evt.ln.loan.schedule-reamortized.v1.
 */
public class PartialPrepaymentService {

    public static final String EVENT_SCHEDULE_REAMORTIZED = "evt.ln.loan.schedule-reamortized.v1";
    private static final BigDecimal MONTHS_PER_YEAR = BigDecimal.valueOf(12);

    private final LoanPrepaymentStore store;

    public PartialPrepaymentService(LoanPrepaymentStore store) {
        this.store = Objects.requireNonNull(store, "store must not be null");
    }

    @Transactional
    public PrepaymentResult applyPartialPrepayment(
            UUID tenantId,
            String loanId,
            BigDecimal prepaymentAmount,
            long expectedVersion,
            String idempotencyKey) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(prepaymentAmount, "prepaymentAmount must not be null");

        if (prepaymentAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Partial prepayment amount must be positive");
        }

        LoanScheduleRecord current = store.findByTenantAndLoanId(tenantId, loanId)
                .orElseThrow(() -> {
                    if (store.existsForAnyTenant(loanId)) {
                        return new SecurityException("Cross-tenant access denied for loan " + loanId);
                    }
                    return new IllegalArgumentException("Loan not found: " + loanId);
                });

        if (current.version() != expectedVersion) {
            throw new OptimisticLockException(
                    "Stale version " + expectedVersion + " (current=" + current.version() + ") for loan " + loanId);
        }
        if (prepaymentAmount.compareTo(current.remainingPrincipal()) >= 0) {
            throw new IllegalArgumentException(
                    "Partial prepayment must be strictly less than remaining principal " + current.remainingPrincipal());
        }

        BigDecimal newPrincipal = current.remainingPrincipal().subtract(prepaymentAmount).setScale(2, RoundingMode.HALF_EVEN);
        List<ReamortizedInstalment> schedule = reamortize(
                newPrincipal, current.annualInterestRate(), current.remainingInstalments(), current.nextDueDate());
        long nextVersion = current.version() + 1;

        LoanScheduleRecord updated = new LoanScheduleRecord(
                tenantId,
                loanId,
                newPrincipal,
                current.annualInterestRate(),
                current.remainingInstalments(),
                current.nextDueDate(),
                nextVersion,
                schedule);

        String payload = String.format(
                "{\"eventType\":\"%s\",\"tenantId\":\"%s\",\"loanId\":\"%s\",\"prepaymentAmount\":\"%s\",\"remainingPrincipal\":\"%s\",\"version\":%d,\"instalments\":%d}",
                EVENT_SCHEDULE_REAMORTIZED, tenantId, loanId, prepaymentAmount.toPlainString(),
                newPrincipal.toPlainString(), nextVersion, schedule.size());

        PrepaymentOutboxEvent outboxEvent = new PrepaymentOutboxEvent(
                UUID.randomUUID(),
                tenantId,
                loanId,
                EVENT_SCHEDULE_REAMORTIZED,
                idempotencyKey,
                payload,
                Instant.now());

        store.saveScheduleAndOutboxAtomically(updated, expectedVersion, outboxEvent);

        return new PrepaymentResult(
                loanId,
                prepaymentAmount.setScale(2, RoundingMode.HALF_EVEN),
                newPrincipal,
                nextVersion,
                schedule,
                EVENT_SCHEDULE_REAMORTIZED);
    }

    static List<ReamortizedInstalment> reamortize(
            BigDecimal principal, BigDecimal annualRate, int instalments, LocalDate firstDueDate) {
        if (instalments <= 0) {
            throw new IllegalArgumentException("Remaining instalments must be positive");
        }
        BigDecimal monthlyRate = annualRate.divide(MONTHS_PER_YEAR, 10, RoundingMode.HALF_EVEN);
        BigDecimal basePrincipal = principal.divide(BigDecimal.valueOf(instalments), 2, RoundingMode.HALF_EVEN);
        BigDecimal outstanding = principal;
        List<ReamortizedInstalment> result = new ArrayList<>(instalments);
        for (int i = 1; i <= instalments; i++) {
            BigDecimal principalPart = (i == instalments) ? outstanding : basePrincipal;
            BigDecimal interestPart = outstanding.multiply(monthlyRate).setScale(2, RoundingMode.HALF_EVEN);
            BigDecimal totalPart = principalPart.add(interestPart);
            result.add(new ReamortizedInstalment(
                    i,
                    firstDueDate.plusMonths(i - 1L),
                    principalPart,
                    interestPart,
                    totalPart));
            outstanding = outstanding.subtract(principalPart);
        }
        return List.copyOf(result);
    }
}
