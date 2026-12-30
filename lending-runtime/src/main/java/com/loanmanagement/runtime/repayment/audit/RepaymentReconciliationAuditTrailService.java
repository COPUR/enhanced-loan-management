package com.loanmanagement.runtime.repayment.audit;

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
 * Single-domain BIAN loan repayment schedule reconciliation and audit trail service enforcing
 * interest-first then principal allocation, exact BigDecimal conservation checks, fail-closed
 * overpayment and negative balance drift guards, optimistic locking, tamper-evident SHA-256
 * hash chaining, and atomic transactional outbox emission.
 */
public class RepaymentReconciliationAuditTrailService {

    private static final int MONEY_SCALE = 2;
    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);

    private final RepaymentAuditStore store;
    private final Clock clock;

    public RepaymentReconciliationAuditTrailService(RepaymentAuditStore store, Clock clock) {
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional(rollbackFor = Exception.class)
    public RepaymentAuditReceipt recordAndApplyRepayment(RepaymentAuditRequest request) {
        Objects.requireNonNull(request, "request must not be null");

        String fingerprint = payloadFingerprint(request);
        Optional<StoredRepaymentAuditIdempotency> existingIdem =
                store.findIdempotency(request.tenantId(), request.idempotencyKey());
        if (existingIdem.isPresent()) {
            StoredRepaymentAuditIdempotency stored = existingIdem.get();
            if (!stored.payloadFingerprint().equals(fingerprint)) {
                throw new RepaymentAuditConflictException(
                        "Idempotency key reused with conflicting payload: " + request.idempotencyKey()
                );
            }
            RepaymentAuditLedgerState currentLoan = loadTenantLoanOrFail(request.tenantId(), request.loanId());
            RepaymentAuditReceipt original = stored.originalReceipt();
            Instant now = Instant.now(clock);
            long nextSeq = currentLoan.lastAuditSequence() + 1L;
            long nextVersion = currentLoan.version() + 1L;
            String entryHash = RepaymentAuditEntry.computeEntryHash(
                    request.tenantId(),
                    request.loanId(),
                    nextSeq,
                    RepaymentAuditTransitionType.REPAYMENT_REPLAYED,
                    RepaymentAuditOutcomeStatus.REPLAYED,
                    request.idempotencyKey(),
                    fingerprint,
                    original.paymentAmount(),
                    original.principalApplied(),
                    original.interestApplied(),
                    currentLoan.remainingPrincipal(),
                    currentLoan.remainingInterestTotal(),
                    request.currency(),
                    request.actorRole(),
                    request.correlationId(),
                    currentLoan.lastAuditHash(),
                    now
            );
            RepaymentAuditEntry replayEntry = new RepaymentAuditEntry(
                    UUID.randomUUID(),
                    request.tenantId(),
                    request.loanId(),
                    nextSeq,
                    RepaymentAuditTransitionType.REPAYMENT_REPLAYED,
                    RepaymentAuditOutcomeStatus.REPLAYED,
                    request.idempotencyKey(),
                    fingerprint,
                    original.paymentAmount(),
                    original.principalApplied(),
                    original.interestApplied(),
                    currentLoan.remainingPrincipal(),
                    currentLoan.remainingInterestTotal(),
                    request.currency(),
                    request.actorRole(),
                    request.correlationId(),
                    currentLoan.lastAuditHash(),
                    entryHash,
                    now
            );
            RepaymentAuditOutboxEvent replayOutbox = buildOutboxEvent(
                    original.repaymentId(),
                    replayEntry,
                    nextVersion,
                    now
            );
            RepaymentAuditLedgerState updatedState = new RepaymentAuditLedgerState(
                    currentLoan.tenantId(),
                    currentLoan.loanId(),
                    currentLoan.currency(),
                    currentLoan.originalPrincipal(),
                    currentLoan.remainingPrincipal(),
                    currentLoan.totalInterestAccrued(),
                    currentLoan.totalPrincipalPaid(),
                    currentLoan.totalInterestPaid(),
                    currentLoan.status(),
                    nextVersion,
                    nextSeq,
                    entryHash,
                    currentLoan.installments()
            );
            store.commitAuditedTransitionAtomically(
                    updatedState,
                    currentLoan.version(),
                    null,
                    replayEntry,
                    replayOutbox
            );
            return original.asReplayed(nextVersion, replayEntry, replayOutbox);
        }

        RepaymentAuditLedgerState loan = loadTenantLoanOrFail(request.tenantId(), request.loanId());
        if (!loan.currency().equals(request.currency())) {
            throw new IllegalArgumentException(
                    "Requested currency " + request.currency() + " does not match loan currency " + loan.currency()
            );
        }
        if (loan.status() == RepaymentLedgerStatus.PAID_OFF) {
            throw new RepaymentBalanceDriftException(
                    "LOAN_ALREADY_PAID_OFF",
                    "Loan is already PAID_OFF; subsequent repayments are rejected"
            );
        }

        Optional<String> preDrift = checkScheduleBalanceInvariants(loan);
        if (preDrift.isPresent()) {
            throw new RepaymentBalanceDriftException("PRE_REPAYMENT_BALANCE_DRIFT", preDrift.get());
        }

        BigDecimal payment = scale(request.paymentAmount());
        BigDecimal payoffRemaining = loan.totalPayoffRemaining();
        if (payment.compareTo(payoffRemaining) > 0) {
            throw new RepaymentBalanceDriftException(
                    "OVERPAYMENT_EXCEEDS_PAYOFF",
                    "Payment " + payment + " exceeds remaining payoff " + payoffRemaining
            );
        }

        AllocationResult allocation = allocateInterestThenPrincipal(loan.installments(), payment);
        BigDecimal newRemainingPrincipal = scale(loan.remainingPrincipal().subtract(allocation.principalApplied()));
        BigDecimal newTotalPrincipalPaid = scale(loan.totalPrincipalPaid().add(allocation.principalApplied()));
        BigDecimal newTotalInterestPaid = scale(loan.totalInterestPaid().add(allocation.interestApplied()));
        BigDecimal newRemainingInterest = allocation.updatedInstallments().stream()
                .map(RepaymentScheduleInstallment::remainingInterest)
                .reduce(ZERO, BigDecimal::add);
        newRemainingInterest = scale(newRemainingInterest);

        if (newRemainingPrincipal.signum() < 0 || newRemainingInterest.signum() < 0) {
            throw new RepaymentBalanceDriftException(
                    "NEGATIVE_BALANCE_DRIFT",
                    "Allocation produced negative remaining balance"
            );
        }

        RepaymentLedgerStatus nextStatus = (newRemainingPrincipal.signum() == 0 && newRemainingInterest.signum() == 0)
                ? RepaymentLedgerStatus.PAID_OFF
                : RepaymentLedgerStatus.ACTIVE;
        RepaymentAuditTransitionType transitionType = nextStatus == RepaymentLedgerStatus.PAID_OFF
                ? RepaymentAuditTransitionType.REPAYMENT_PAID_OFF
                : RepaymentAuditTransitionType.REPAYMENT_APPLIED;

        Instant now = Instant.now(clock);
        UUID repaymentId = UUID.randomUUID();
        long nextSeq = loan.lastAuditSequence() + 1L;
        long nextVersion = loan.version() + 1L;

        String entryHash = RepaymentAuditEntry.computeEntryHash(
                request.tenantId(),
                request.loanId(),
                nextSeq,
                transitionType,
                RepaymentAuditOutcomeStatus.ACCEPTED,
                request.idempotencyKey(),
                fingerprint,
                payment,
                allocation.principalApplied(),
                allocation.interestApplied(),
                newRemainingPrincipal,
                newRemainingInterest,
                request.currency(),
                request.actorRole(),
                request.correlationId(),
                loan.lastAuditHash(),
                now
        );

        RepaymentAuditEntry auditEntry = new RepaymentAuditEntry(
                UUID.randomUUID(),
                request.tenantId(),
                request.loanId(),
                nextSeq,
                transitionType,
                RepaymentAuditOutcomeStatus.ACCEPTED,
                request.idempotencyKey(),
                fingerprint,
                payment,
                allocation.principalApplied(),
                allocation.interestApplied(),
                newRemainingPrincipal,
                newRemainingInterest,
                request.currency(),
                request.actorRole(),
                request.correlationId(),
                loan.lastAuditHash(),
                entryHash,
                now
        );

        RepaymentAuditOutboxEvent outboxEvent = buildOutboxEvent(repaymentId, auditEntry, nextVersion, now);

        RepaymentAuditLedgerState updatedState = new RepaymentAuditLedgerState(
                loan.tenantId(),
                loan.loanId(),
                loan.currency(),
                loan.originalPrincipal(),
                newRemainingPrincipal,
                loan.totalInterestAccrued(),
                newTotalPrincipalPaid,
                newTotalInterestPaid,
                nextStatus,
                nextVersion,
                nextSeq,
                entryHash,
                allocation.updatedInstallments()
        );

        Optional<String> postDrift = checkScheduleBalanceInvariants(updatedState);
        if (postDrift.isPresent()) {
            throw new RepaymentBalanceDriftException("POST_REPAYMENT_BALANCE_DRIFT", postDrift.get());
        }

        RepaymentAuditReceipt receipt = new RepaymentAuditReceipt(
                repaymentId,
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                payment,
                allocation.principalApplied(),
                allocation.interestApplied(),
                newRemainingPrincipal,
                newRemainingInterest,
                request.currency(),
                nextStatus,
                nextVersion,
                false,
                auditEntry,
                outboxEvent
        );

        store.commitAuditedTransitionAtomically(
                updatedState,
                request.expectedVersion(),
                new StoredRepaymentAuditIdempotency(request.idempotencyKey(), fingerprint, receipt),
                auditEntry,
                outboxEvent
        );

        return receipt;
    }

    @Transactional(readOnly = true)
    public RepaymentAuditVerificationReport verifyAuditTrailAndReconcile(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");

        RepaymentAuditLedgerState loan = loadTenantLoanOrFail(tenantId, loanId);
        List<RepaymentAuditEntry> entries = store.findAuditTrail(tenantId, loanId);

        BigDecimal auditedPrincipalPaid = ZERO;
        BigDecimal auditedInterestPaid = ZERO;
        boolean chainIntact = true;
        String brokenReason = "";
        String expectedPrevHash = RepaymentAuditEntry.GENESIS_HASH;
        long expectedSeq = 1L;

        for (RepaymentAuditEntry entry : entries) {
            if (entry.sequenceNumber() != expectedSeq) {
                chainIntact = false;
                brokenReason = "sequence gap at expected=" + expectedSeq + " actual=" + entry.sequenceNumber();
                break;
            }
            if (!expectedPrevHash.equals(entry.previousHash())) {
                chainIntact = false;
                brokenReason = "previousHash mismatch at seq=" + expectedSeq;
                break;
            }
            String recomputed = RepaymentAuditEntry.computeEntryHash(
                    entry.tenantId(),
                    entry.loanId(),
                    entry.sequenceNumber(),
                    entry.transitionType(),
                    entry.outcome(),
                    entry.idempotencyKey(),
                    entry.payloadFingerprint(),
                    entry.paymentAmount(),
                    entry.principalApplied(),
                    entry.interestApplied(),
                    entry.remainingPrincipalAfter(),
                    entry.remainingInterestAfter(),
                    entry.currency(),
                    entry.actorRole(),
                    entry.correlationId(),
                    entry.previousHash(),
                    entry.recordedAt()
            );
            if (!recomputed.equals(entry.entryHash())) {
                chainIntact = false;
                brokenReason = "entry hash mismatch at seq=" + expectedSeq;
                break;
            }
            if ((entry.transitionType() == RepaymentAuditTransitionType.REPAYMENT_APPLIED
                    || entry.transitionType() == RepaymentAuditTransitionType.REPAYMENT_PAID_OFF)
                    && entry.outcome() == RepaymentAuditOutcomeStatus.ACCEPTED) {
                auditedPrincipalPaid = scale(auditedPrincipalPaid.add(entry.principalApplied()));
                auditedInterestPaid = scale(auditedInterestPaid.add(entry.interestApplied()));
            }
            expectedPrevHash = entry.entryHash();
            expectedSeq += 1L;
        }

        Optional<String> scheduleDrift = checkScheduleBalanceInvariants(loan);
        boolean scheduleBalanced = scheduleDrift.isEmpty();
        if (chainIntact && !scheduleBalanced) {
            brokenReason = scheduleDrift.get();
        }

        BigDecimal principalVariance = scale(loan.totalPrincipalPaid().subtract(auditedPrincipalPaid).abs());
        BigDecimal interestVariance = scale(loan.totalInterestPaid().subtract(auditedInterestPaid).abs());
        boolean reconciled = chainIntact
                && scheduleBalanced
                && !entries.isEmpty()
                && principalVariance.compareTo(ZERO) == 0
                && interestVariance.compareTo(ZERO) == 0;

        return new RepaymentAuditVerificationReport(
                tenantId,
                loanId,
                entries.size(),
                chainIntact,
                scheduleBalanced,
                reconciled,
                loan.originalPrincipal(),
                loan.remainingPrincipal(),
                auditedPrincipalPaid,
                auditedInterestPaid,
                principalVariance,
                interestVariance,
                brokenReason
        );
    }

    private Optional<String> checkScheduleBalanceInvariants(RepaymentAuditLedgerState loan) {
        if (loan.originalPrincipal().signum() <= 0) {
            return Optional.of("originalPrincipal must be positive");
        }
        if (loan.remainingPrincipal().signum() < 0
                || loan.totalPrincipalPaid().signum() < 0
                || loan.totalInterestPaid().signum() < 0
                || loan.totalInterestAccrued().signum() < 0) {
            return Optional.of("negative ledger balance detected");
        }
        if (loan.installments().isEmpty()) {
            return Optional.of("repayment schedule must contain at least one installment");
        }
        BigDecimal principalConservation = scale(loan.remainingPrincipal().add(loan.totalPrincipalPaid()));
        if (principalConservation.compareTo(loan.originalPrincipal()) != 0) {
            return Optional.of("principal conservation violated: remaining+paid="
                    + principalConservation + " != original=" + loan.originalPrincipal());
        }

        BigDecimal sumScheduledPrincipal = ZERO;
        BigDecimal sumScheduledInterest = ZERO;
        BigDecimal sumPaidPrincipal = ZERO;
        BigDecimal sumPaidInterest = ZERO;
        BigDecimal sumRemainingPrincipal = ZERO;

        for (RepaymentScheduleInstallment inst : loan.installments()) {
            if (inst.remainingPrincipal().signum() < 0 || inst.remainingInterest().signum() < 0) {
                return Optional.of("installment " + inst.installmentNumber() + " has negative remaining balance");
            }
            sumScheduledPrincipal = scale(sumScheduledPrincipal.add(inst.scheduledPrincipal()));
            sumScheduledInterest = scale(sumScheduledInterest.add(inst.scheduledInterest()));
            sumPaidPrincipal = scale(sumPaidPrincipal.add(inst.paidPrincipal()));
            sumPaidInterest = scale(sumPaidInterest.add(inst.paidInterest()));
            sumRemainingPrincipal = scale(sumRemainingPrincipal.add(inst.remainingPrincipal()));
        }

        if (sumScheduledPrincipal.compareTo(loan.originalPrincipal()) != 0) {
            return Optional.of("schedule scheduledPrincipal sum " + sumScheduledPrincipal
                    + " != originalPrincipal " + loan.originalPrincipal());
        }
        if (sumScheduledInterest.compareTo(loan.totalInterestAccrued()) != 0) {
            return Optional.of("schedule scheduledInterest sum " + sumScheduledInterest
                    + " != totalInterestAccrued " + loan.totalInterestAccrued());
        }
        if (sumPaidPrincipal.compareTo(loan.totalPrincipalPaid()) != 0) {
            return Optional.of("schedule paidPrincipal sum " + sumPaidPrincipal
                    + " != totalPrincipalPaid " + loan.totalPrincipalPaid());
        }
        if (sumPaidInterest.compareTo(loan.totalInterestPaid()) != 0) {
            return Optional.of("schedule paidInterest sum " + sumPaidInterest
                    + " != totalInterestPaid " + loan.totalInterestPaid());
        }
        if (sumRemainingPrincipal.compareTo(loan.remainingPrincipal()) != 0) {
            return Optional.of("schedule remainingPrincipal sum " + sumRemainingPrincipal
                    + " != remainingPrincipal " + loan.remainingPrincipal());
        }
        return Optional.empty();
    }

    private static AllocationResult allocateInterestThenPrincipal(
            List<RepaymentScheduleInstallment> installments,
            BigDecimal paymentAmount
    ) {
        BigDecimal remainingPayment = scale(paymentAmount);
        BigDecimal totalInterestApplied = ZERO;
        BigDecimal totalPrincipalApplied = ZERO;
        List<RepaymentScheduleInstallment> updated = new ArrayList<>(installments.size());

        for (RepaymentScheduleInstallment inst : installments) {
            if (remainingPayment.signum() == 0) {
                updated.add(inst);
                continue;
            }
            BigDecimal interestDue = inst.remainingInterest();
            BigDecimal interestPaidNow = remainingPayment.min(interestDue);
            remainingPayment = scale(remainingPayment.subtract(interestPaidNow));
            totalInterestApplied = scale(totalInterestApplied.add(interestPaidNow));

            BigDecimal principalDue = inst.remainingPrincipal();
            BigDecimal principalPaidNow = remainingPayment.min(principalDue);
            remainingPayment = scale(remainingPayment.subtract(principalPaidNow));
            totalPrincipalApplied = scale(totalPrincipalApplied.add(principalPaidNow));

            updated.add(inst.withAdditionalPayments(principalPaidNow, interestPaidNow));
        }

        if (remainingPayment.signum() != 0) {
            throw new RepaymentBalanceDriftException(
                    "UNALLOCATED_OVERPAYMENT_DRIFT",
                    "Unallocated payment remainder detected: " + remainingPayment
            );
        }

        return new AllocationResult(totalPrincipalApplied, totalInterestApplied, List.copyOf(updated));
    }

    private RepaymentAuditLedgerState loadTenantLoanOrFail(UUID tenantId, UUID loanId) {
        Optional<RepaymentAuditLedgerState> optionalLoan = store.findLoan(tenantId, loanId);
        if (optionalLoan.isEmpty()) {
            if (store.existsLoanInAnyTenant(loanId)) {
                throw new SecurityException("Cross-tenant access denied for loan " + loanId);
            }
            throw new IllegalArgumentException("Loan not found: " + loanId);
        }
        return optionalLoan.get();
    }

    private static RepaymentAuditOutboxEvent buildOutboxEvent(
            UUID repaymentId,
            RepaymentAuditEntry entry,
            long version,
            Instant now
    ) {
        String payloadJson = String.format(
                "{\"repaymentId\":\"%s\",\"auditEntryId\":\"%s\",\"tenantId\":\"%s\",\"loanId\":\"%s\",\"sequenceNumber\":%d,\"transitionType\":\"%s\",\"outcome\":\"%s\",\"idempotencyKey\":\"%s\",\"paymentAmount\":\"%s\",\"principalApplied\":\"%s\",\"interestApplied\":\"%s\",\"remainingPrincipalAfter\":\"%s\",\"remainingInterestAfter\":\"%s\",\"currency\":\"%s\",\"entryHash\":\"%s\",\"version\":%d}",
                repaymentId,
                entry.auditEntryId(),
                entry.tenantId(),
                entry.loanId(),
                entry.sequenceNumber(),
                entry.transitionType().name(),
                entry.outcome().name(),
                entry.idempotencyKey(),
                scale(entry.paymentAmount()).toPlainString(),
                scale(entry.principalApplied()).toPlainString(),
                scale(entry.interestApplied()).toPlainString(),
                scale(entry.remainingPrincipalAfter()).toPlainString(),
                scale(entry.remainingInterestAfter()).toPlainString(),
                entry.currency(),
                entry.entryHash(),
                version
        );
        return new RepaymentAuditOutboxEvent(
                UUID.randomUUID(),
                entry.tenantId(),
                entry.loanId(),
                RepaymentAuditOutboxEvent.EVENT_TYPE,
                payloadJson,
                now
        );
    }

    private static BigDecimal scale(BigDecimal value) {
        return value.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);
    }

    private static String payloadFingerprint(RepaymentAuditRequest request) {
        String canonical = String.join(
                "|",
                request.tenantId().toString(),
                request.loanId().toString(),
                scale(request.paymentAmount()).toPlainString(),
                request.currency(),
                request.actorRole()
        );
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }

    private record AllocationResult(
            BigDecimal principalApplied,
            BigDecimal interestApplied,
            List<RepaymentScheduleInstallment> updatedInstallments
    ) {
    }
}
