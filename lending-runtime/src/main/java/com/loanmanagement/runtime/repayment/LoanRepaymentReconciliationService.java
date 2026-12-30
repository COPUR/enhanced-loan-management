package com.loanmanagement.runtime.repayment;

import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Single-domain BIAN loan repayment allocation and schedule reconciliation service.
 * Enforces exact BigDecimal principal-interest split, overpayment / negative balance drift guard,
 * idempotency replay protection, optimistic locking, and transactional outbox emission.
 */
public class LoanRepaymentReconciliationService {

    private static final int MONEY_SCALE = 2;
    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);

    private final LoanRepaymentScheduleStore store;
    private final Clock clock;

    public LoanRepaymentReconciliationService(LoanRepaymentScheduleStore store, Clock clock) {
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional
    public RepaymentAllocationReceipt allocateRepayment(RepaymentAllocationRequest request) {
        Objects.requireNonNull(request, "request must not be null");

        String fingerprint = payloadFingerprint(request);
        Optional<RepaymentIdempotencyRecord> existingIdem =
                store.findIdempotencyRecord(request.tenantId(), request.idempotencyKey());
        if (existingIdem.isPresent()) {
            RepaymentIdempotencyRecord record = existingIdem.get();
            if (!record.payloadFingerprint().equals(fingerprint)) {
                throw new IllegalStateException(
                        "Idempotency key reused with different payload: " + request.idempotencyKey()
                );
            }
            return record.receipt().asReplayed();
        }

        LoanRepaymentLedgerRecord loan = loadTenantLoanOrFail(request.tenantId(), request.loanId());

        if (loan.status() != RepaymentScheduleStatus.ACTIVE) {
            throw new IllegalStateException("Loan must be ACTIVE for repayment, found: " + loan.status());
        }
        if (!loan.currency().equals(request.currency())) {
            throw new IllegalArgumentException(
                    "Requested currency " + request.currency() + " does not match loan currency " + loan.currency()
            );
        }

        ScheduleReconciliationReport preCheck = evaluateReconciliation(loan);
        if (!preCheck.reconciled()) {
            throw new RepaymentBalanceDriftException(
                    "Pre-allocation schedule balance drift detected: drift=" + preCheck.principalDrift()
            );
        }

        BigDecimal payment = scale(request.paymentAmount());
        BigDecimal accruedInterest = scale(loan.accruedInterest());
        BigDecimal remainingPrincipal = scale(loan.remainingPrincipal());
        BigDecimal maxPayable = accruedInterest.add(remainingPrincipal);

        if (payment.compareTo(maxPayable) > 0) {
            throw new RepaymentBalanceDriftException(
                    "Payment " + payment + " exceeds total outstanding balance " + maxPayable + " (overpayment rejected)"
            );
        }

        BigDecimal interestAllocated = payment.min(accruedInterest);
        BigDecimal principalAllocated = payment.subtract(interestAllocated);
        BigDecimal newAccruedInterest = accruedInterest.subtract(interestAllocated);
        BigDecimal newRemainingPrincipal = remainingPrincipal.subtract(principalAllocated);

        List<ScheduleInstallmentRecord> updatedInstallments =
                applyToInstallments(loan.installments(), interestAllocated, principalAllocated);

        RepaymentScheduleStatus newStatus =
                newRemainingPrincipal.compareTo(ZERO) == 0 && newAccruedInterest.compareTo(ZERO) == 0
                        ? RepaymentScheduleStatus.PAID_OFF
                        : RepaymentScheduleStatus.ACTIVE;

        long nextVersion = loan.version() + 1L;
        LoanRepaymentLedgerRecord updatedLoan = new LoanRepaymentLedgerRecord(
                loan.tenantId(),
                loan.loanId(),
                scale(loan.originalPrincipal()),
                newRemainingPrincipal,
                newAccruedInterest,
                loan.currency(),
                newStatus,
                updatedInstallments,
                nextVersion
        );

        ScheduleReconciliationReport postCheck = evaluateReconciliation(updatedLoan);
        if (!postCheck.reconciled()) {
            throw new RepaymentBalanceDriftException(
                    "Post-allocation reconciliation invariant failed: drift=" + postCheck.principalDrift()
            );
        }

        Instant now = Instant.now(clock);
        UUID repaymentId = UUID.randomUUID();
        String payloadJson = String.format(
                "{\"repaymentId\":\"%s\",\"tenantId\":\"%s\",\"loanId\":\"%s\",\"idempotencyKey\":\"%s\",\"paymentAmount\":\"%s\",\"interestAllocated\":\"%s\",\"principalAllocated\":\"%s\",\"remainingPrincipal\":\"%s\",\"currency\":\"%s\",\"status\":\"%s\",\"version\":%d}",
                repaymentId,
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                payment.toPlainString(),
                interestAllocated.toPlainString(),
                principalAllocated.toPlainString(),
                newRemainingPrincipal.toPlainString(),
                request.currency(),
                newStatus.name(),
                nextVersion
        );

        RepaymentOutboxEvent outboxEvent = new RepaymentOutboxEvent(
                UUID.randomUUID(),
                request.tenantId(),
                request.loanId(),
                RepaymentOutboxEvent.EVENT_TYPE,
                payloadJson,
                now
        );

        RepaymentAllocationReceipt receipt = new RepaymentAllocationReceipt(
                repaymentId,
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                payment,
                interestAllocated,
                principalAllocated,
                newRemainingPrincipal,
                newAccruedInterest,
                request.currency(),
                newStatus,
                nextVersion,
                false,
                outboxEvent
        );

        store.commitRepaymentAtomically(
                updatedLoan,
                request.expectedVersion(),
                new RepaymentIdempotencyRecord(request.idempotencyKey(), fingerprint, receipt),
                outboxEvent
        );

        return receipt;
    }

    @Transactional(readOnly = true)
    public ScheduleReconciliationReport reconcileSchedule(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        LoanRepaymentLedgerRecord loan = loadTenantLoanOrFail(tenantId, loanId);
        return evaluateReconciliation(loan);
    }

    private ScheduleReconciliationReport evaluateReconciliation(LoanRepaymentLedgerRecord loan) {
        BigDecimal originalPrincipal = scale(loan.originalPrincipal());
        BigDecimal remainingPrincipal = scale(loan.remainingPrincipal());
        BigDecimal accruedInterest = scale(loan.accruedInterest());

        BigDecimal scheduledPrincipalTotal = ZERO;
        BigDecimal totalPrincipalPaid = ZERO;
        for (ScheduleInstallmentRecord inst : loan.installments()) {
            scheduledPrincipalTotal = scheduledPrincipalTotal.add(scale(inst.scheduledPrincipal()));
            totalPrincipalPaid = totalPrincipalPaid.add(scale(inst.paidPrincipal()));
        }

        boolean negativeBalance = remainingPrincipal.compareTo(ZERO) < 0 || accruedInterest.compareTo(ZERO) < 0;
        BigDecimal scheduleDiff = originalPrincipal.subtract(scheduledPrincipalTotal).abs();
        BigDecimal balanceDiff = originalPrincipal.subtract(totalPrincipalPaid.add(remainingPrincipal)).abs();
        BigDecimal principalDrift = scheduleDiff.max(balanceDiff);

        boolean reconciled = !negativeBalance
                && scheduleDiff.compareTo(ZERO) == 0
                && balanceDiff.compareTo(ZERO) == 0;

        return new ScheduleReconciliationReport(
                loan.tenantId(),
                loan.loanId(),
                originalPrincipal,
                scheduledPrincipalTotal,
                totalPrincipalPaid,
                remainingPrincipal,
                principalDrift,
                reconciled,
                negativeBalance
        );
    }

    private static List<ScheduleInstallmentRecord> applyToInstallments(
            List<ScheduleInstallmentRecord> installments,
            BigDecimal interestToApply,
            BigDecimal principalToApply
    ) {
        BigDecimal interestLeft = interestToApply;
        BigDecimal principalLeft = principalToApply;
        List<ScheduleInstallmentRecord> updated = new ArrayList<>(installments.size());

        for (ScheduleInstallmentRecord inst : installments) {
            BigDecimal schedInt = scale(inst.scheduledInterest());
            BigDecimal paidInt = scale(inst.paidInterest());
            BigDecimal intDue = schedInt.subtract(paidInt).max(ZERO);
            BigDecimal intApplied = interestLeft.min(intDue);
            BigDecimal newPaidInt = paidInt.add(intApplied);
            interestLeft = interestLeft.subtract(intApplied);

            BigDecimal schedPrin = scale(inst.scheduledPrincipal());
            BigDecimal paidPrin = scale(inst.paidPrincipal());
            BigDecimal prinDue = schedPrin.subtract(paidPrin).max(ZERO);
            BigDecimal prinApplied = principalLeft.min(prinDue);
            BigDecimal newPaidPrin = paidPrin.add(prinApplied);
            principalLeft = principalLeft.subtract(prinApplied);

            boolean settled = newPaidPrin.compareTo(schedPrin) >= 0 && newPaidInt.compareTo(schedInt) >= 0;
            updated.add(new ScheduleInstallmentRecord(
                    inst.installmentNumber(),
                    schedPrin,
                    schedInt,
                    newPaidPrin,
                    newPaidInt,
                    settled
            ));
        }
        return updated;
    }

    private LoanRepaymentLedgerRecord loadTenantLoanOrFail(UUID tenantId, UUID loanId) {
        Optional<LoanRepaymentLedgerRecord> optionalLoan = store.findLoan(tenantId, loanId);
        if (optionalLoan.isEmpty()) {
            if (store.existsLoanInAnyTenant(loanId)) {
                throw new SecurityException("Cross-tenant access denied for loan " + loanId);
            }
            throw new IllegalArgumentException("Loan not found: " + loanId);
        }
        return optionalLoan.get();
    }

    private static BigDecimal scale(BigDecimal value) {
        return value.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);
    }

    private static String payloadFingerprint(RepaymentAllocationRequest request) {
        String canonical = String.join(
                "|",
                request.tenantId().toString(),
                request.loanId().toString(),
                scale(request.paymentAmount()).toPlainString(),
                request.currency()
        );
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }
}
