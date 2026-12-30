package com.loanmanagement.runtime.repayment;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;

/**
 * Single-domain BIAN loan repayment allocation and schedule reconciliation guard.
 * Applies repayments strictly interest-first then principal, enforces exact BigDecimal
 * conservation checks pre- and post-allocation, rejects overpayments or drift fail-closed,
 * and persists ledger updates atomically with transactional outbox events.
 */
public class LoanRepaymentReconciliationService {

    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_EVEN);

    private final LoanRepaymentScheduleStore store;
    private final Clock clock;

    public LoanRepaymentReconciliationService(LoanRepaymentScheduleStore store) {
        this(store, Clock.systemUTC());
    }

    public LoanRepaymentReconciliationService(LoanRepaymentScheduleStore store, Clock clock) {
        this.store = Objects.requireNonNull(store, "store is required");
        this.clock = Objects.requireNonNull(clock, "clock is required");
    }

    @Transactional
    public RepaymentAllocationReceipt applyRepayment(RepaymentAllocationRequest request) {
        Objects.requireNonNull(request, "request is required");

        Optional<RepaymentIdempotencyRecord> existingIdempotency =
                store.findIdempotency(request.tenantId(), request.idempotencyKey());
        if (existingIdempotency.isPresent()) {
            RepaymentIdempotencyRecord record = existingIdempotency.get();
            if (!record.requestFingerprint().equals(request.canonicalFingerprint())) {
                throw new RepaymentBalanceDriftException(
                        "IDEMPOTENCY_PAYLOAD_CONFLICT",
                        "Idempotency key already bound to a different repayment payload");
            }
            return record.receipt().asReplay();
        }

        LoanRepaymentLedgerRecord loan = store.findLoan(request.tenantId(), request.loanId())
                .orElseThrow(() -> new IllegalArgumentException("Loan not found: " + request.loanId()));

        if (!loan.currency().equalsIgnoreCase(request.currency())) {
            throw new IllegalArgumentException(
                    "Currency mismatch: expected " + loan.currency() + " but got " + request.currency());
        }

        if (loan.status() == RepaymentScheduleStatus.PAID_OFF) {
            throw new RepaymentBalanceDriftException(
                    "LOAN_ALREADY_PAID_OFF",
                    "Loan is already PAID_OFF; subsequent repayments are rejected");
        }

        ScheduleReconciliationReport preReport = reconcile(loan);
        if (!preReport.balanced()) {
            throw new RepaymentBalanceDriftException(
                    "PRE_REPAYMENT_BALANCE_DRIFT", preReport.diagnosticMessage());
        }

        BigDecimal payment = request.paymentAmount().setScale(2, RoundingMode.HALF_EVEN);
        BigDecimal payoffRemaining = loan.totalPayoffRemaining();
        if (payment.compareTo(payoffRemaining) > 0) {
            throw new RepaymentBalanceDriftException(
                    "OVERPAYMENT_EXCEEDS_PAYOFF",
                    "Payment " + payment + " exceeds remaining payoff " + payoffRemaining);
        }

        AllocationOutcome outcome = allocateInterestThenPrincipal(loan.installments(), payment);
        BigDecimal newRemainingPrincipal = loan.remainingPrincipal()
                .subtract(outcome.principalApplied())
                .setScale(2, RoundingMode.HALF_EVEN);
        BigDecimal newTotalPrincipalPaid = loan.totalPrincipalPaid()
                .add(outcome.principalApplied())
                .setScale(2, RoundingMode.HALF_EVEN);
        BigDecimal newTotalInterestPaid = loan.totalInterestPaid()
                .add(outcome.interestApplied())
                .setScale(2, RoundingMode.HALF_EVEN);

        BigDecimal remainingInterestAfter = outcome.updatedInstallments().stream()
                .map(ScheduleInstallmentRecord::remainingInterest)
                .reduce(ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_EVEN);

        RepaymentScheduleStatus newStatus = (newRemainingPrincipal.signum() == 0
                && remainingInterestAfter.signum() == 0)
                ? RepaymentScheduleStatus.PAID_OFF
                : RepaymentScheduleStatus.ACTIVE;

        Instant now = clock.instant();
        LoanRepaymentLedgerRecord updatedLoan = new LoanRepaymentLedgerRecord(
                loan.tenantId(),
                loan.loanId(),
                loan.currency(),
                loan.originalPrincipal(),
                newRemainingPrincipal,
                loan.totalInterestAccrued(),
                newTotalInterestPaid,
                newTotalPrincipalPaid,
                newStatus,
                loan.version() + 1L,
                outcome.updatedInstallments(),
                now);

        ScheduleReconciliationReport postReport = reconcile(updatedLoan);
        if (!postReport.balanced()) {
            throw new RepaymentBalanceDriftException(
                    "POST_REPAYMENT_BALANCE_DRIFT", postReport.diagnosticMessage());
        }

        store.saveLoanWithOptimisticLock(updatedLoan, request.expectedVersion());

        UUID outboxEventId = UUID.randomUUID();
        RepaymentOutboxEvent outboxEvent = new RepaymentOutboxEvent(
                outboxEventId,
                updatedLoan.tenantId(),
                updatedLoan.loanId(),
                RepaymentOutboxEvent.EVENT_TYPE_REPAYMENT_RECONCILED,
                request.idempotencyKey(),
                buildOutboxPayload(request, outcome, updatedLoan),
                now);
        store.appendOutbox(outboxEvent);

        RepaymentAllocationReceipt receipt = new RepaymentAllocationReceipt(
                updatedLoan.tenantId(),
                updatedLoan.loanId(),
                request.idempotencyKey(),
                payment,
                outcome.interestApplied(),
                outcome.principalApplied(),
                updatedLoan.remainingPrincipal(),
                remainingInterestAfter,
                updatedLoan.status(),
                updatedLoan.version(),
                false,
                outboxEventId,
                postReport);

        store.saveIdempotency(new RepaymentIdempotencyRecord(
                request.tenantId(),
                request.idempotencyKey(),
                request.canonicalFingerprint(),
                receipt,
                now));

        return receipt;
    }

    public ScheduleReconciliationReport reconcile(LoanRepaymentLedgerRecord loan) {
        Objects.requireNonNull(loan, "loan is required");
        BigDecimal ledgerRemaining = loan.remainingPrincipal();
        BigDecimal scheduleRemaining = loan.scheduledRemainingPrincipal();
        BigDecimal ledgerPaid = loan.totalPrincipalPaid();
        BigDecimal original = loan.originalPrincipal();

        if (ledgerRemaining.signum() < 0) {
            return new ScheduleReconciliationReport(
                    loan.tenantId(),
                    loan.loanId(),
                    ledgerRemaining,
                    scheduleRemaining,
                    ledgerPaid,
                    original,
                    ledgerRemaining,
                    false,
                    "Negative remaining principal balance detected: " + ledgerRemaining);
        }

        BigDecimal scheduleDrift = ledgerRemaining.subtract(scheduleRemaining).setScale(2, RoundingMode.HALF_EVEN);
        if (scheduleDrift.signum() != 0) {
            return new ScheduleReconciliationReport(
                    loan.tenantId(),
                    loan.loanId(),
                    ledgerRemaining,
                    scheduleRemaining,
                    ledgerPaid,
                    original,
                    scheduleDrift,
                    false,
                    "Ledger remaining principal does not match schedule sum; drift=" + scheduleDrift);
        }

        BigDecimal conservationDrift = ledgerPaid.add(ledgerRemaining)
                .subtract(original)
                .setScale(2, RoundingMode.HALF_EVEN);
        if (conservationDrift.signum() != 0) {
            return new ScheduleReconciliationReport(
                    loan.tenantId(),
                    loan.loanId(),
                    ledgerRemaining,
                    scheduleRemaining,
                    ledgerPaid,
                    original,
                    conservationDrift,
                    false,
                    "Principal conservation violated: paid + remaining != original; drift=" + conservationDrift);
        }

        return new ScheduleReconciliationReport(
                loan.tenantId(),
                loan.loanId(),
                ledgerRemaining,
                scheduleRemaining,
                ledgerPaid,
                original,
                ZERO,
                true,
                "BALANCED");
    }

    private static AllocationOutcome allocateInterestThenPrincipal(
            List<ScheduleInstallmentRecord> installments, BigDecimal payment) {
        List<ScheduleInstallmentRecord> sorted = installments.stream()
                .sorted(Comparator.comparingInt(ScheduleInstallmentRecord::installmentNumber))
                .toList();

        BigDecimal remaining = payment;
        BigDecimal interestApplied = ZERO;
        BigDecimal principalApplied = ZERO;
        List<ScheduleInstallmentRecord> updated = new ArrayList<>(sorted.size());

        for (ScheduleInstallmentRecord inst : sorted) {
            if (inst.settled() || remaining.signum() == 0) {
                updated.add(inst);
                continue;
            }
            BigDecimal interestPay = remaining.min(inst.remainingInterest()).setScale(2, RoundingMode.HALF_EVEN);
            remaining = remaining.subtract(interestPay).setScale(2, RoundingMode.HALF_EVEN);
            interestApplied = interestApplied.add(interestPay).setScale(2, RoundingMode.HALF_EVEN);

            BigDecimal principalPay = remaining.min(inst.remainingPrincipal()).setScale(2, RoundingMode.HALF_EVEN);
            remaining = remaining.subtract(principalPay).setScale(2, RoundingMode.HALF_EVEN);
            principalApplied = principalApplied.add(principalPay).setScale(2, RoundingMode.HALF_EVEN);

            BigDecimal newPaidInterest = inst.paidInterest().add(interestPay).setScale(2, RoundingMode.HALF_EVEN);
            BigDecimal newPaidPrincipal = inst.paidPrincipal().add(principalPay).setScale(2, RoundingMode.HALF_EVEN);
            boolean settled = newPaidInterest.compareTo(inst.scheduledInterest()) == 0
                    && newPaidPrincipal.compareTo(inst.scheduledPrincipal()) == 0;

            updated.add(new ScheduleInstallmentRecord(
                    inst.installmentNumber(),
                    inst.scheduledPrincipal(),
                    inst.scheduledInterest(),
                    newPaidPrincipal,
                    newPaidInterest,
                    settled));
        }

        return new AllocationOutcome(interestApplied, principalApplied, List.copyOf(updated));
    }

    private static String buildOutboxPayload(
            RepaymentAllocationRequest request,
            AllocationOutcome outcome,
            LoanRepaymentLedgerRecord updatedLoan) {
        return "{\"tenantId\":\"" + updatedLoan.tenantId()
                + "\",\"loanId\":\"" + updatedLoan.loanId()
                + "\",\"idempotencyKey\":\"" + request.idempotencyKey()
                + "\",\"currency\":\"" + updatedLoan.currency()
                + "\",\"totalApplied\":\"" + request.paymentAmount().toPlainString()
                + "\",\"interestApplied\":\"" + outcome.interestApplied().toPlainString()
                + "\",\"principalApplied\":\"" + outcome.principalApplied().toPlainString()
                + "\",\"remainingPrincipalAfter\":\"" + updatedLoan.remainingPrincipal().toPlainString()
                + "\",\"statusAfter\":\"" + updatedLoan.status().name()
                + "\",\"versionAfter\":" + updatedLoan.version() + "}";
    }

    private record AllocationOutcome(
            BigDecimal interestApplied,
            BigDecimal principalApplied,
            List<ScheduleInstallmentRecord> updatedInstallments) {
    }
}
