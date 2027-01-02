package com.loanmanagement.runtime.repayment.concurrency;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditConflictException;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditReceipt;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditVerificationReport;
import com.loanmanagement.runtime.repayment.audit.RepaymentBalanceDriftException;
import com.loanmanagement.runtime.repayment.audit.RepaymentLedgerStatus;
import com.loanmanagement.runtime.repayment.audit.RepaymentReconciliationAuditTrailService;
import com.loanmanagement.runtime.repayment.audit.RepaymentScheduleInstallment;
import com.loanmanagement.runtime.repayment.audit.StoredRepaymentAuditIdempotency;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Single-domain BIAN loan repayment schedule reconciliation and principal-interest balance check
 * concurrency guard service.
 *
 * Enforces per-tenant fair concurrency bulkheads, per-(tenant, loan) fair locking with monotonic
 * fencing tokens, optimistic locking, idempotent thundering-herd coalescing, fail-closed overpayment
 * and schedule balance drift rejection, append-only contention audit events, and single-domain
 * transactional outbox emission.
 */
public class RepaymentReconciliationConcurrencyGuardService {

    private static final int MONEY_SCALE = 2;
    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);

    private final RepaymentAuditStore auditStore;
    private final RepaymentConcurrencyStore concurrencyStore;
    private final RepaymentReconciliationAuditTrailService auditService;
    private final RepaymentConcurrencyPolicy policy;
    private final Clock clock;

    private final Map<UUID, Semaphore> tenantBulkheads = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> loanLocks = new ConcurrentHashMap<>();

    public RepaymentReconciliationConcurrencyGuardService(
            RepaymentAuditStore auditStore,
            RepaymentConcurrencyStore concurrencyStore,
            Clock clock
    ) {
        this(auditStore, concurrencyStore, RepaymentConcurrencyPolicy.defaults(), clock);
    }

    public RepaymentReconciliationConcurrencyGuardService(
            RepaymentAuditStore auditStore,
            RepaymentConcurrencyStore concurrencyStore,
            RepaymentConcurrencyPolicy policy,
            Clock clock
    ) {
        this.auditStore = Objects.requireNonNull(auditStore, "auditStore must not be null");
        this.concurrencyStore = Objects.requireNonNull(concurrencyStore, "concurrencyStore must not be null");
        this.policy = Objects.requireNonNull(policy, "policy must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.auditService = new RepaymentReconciliationAuditTrailService(auditStore, clock);
    }

    @Transactional(rollbackFor = Exception.class)
    public RepaymentConcurrencyReceipt executeRepaymentConcurrently(RepaymentAuditRequest request) {
        return executeRepaymentConcurrentlyWithHook(request, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public RepaymentConcurrencyReceipt executeRepaymentConcurrentlyWithHook(
            RepaymentAuditRequest request,
            Runnable inLockHook
    ) {
        Objects.requireNonNull(request, "request must not be null");
        validateRequestBounds(request);

        UUID tenantId = request.tenantId();
        UUID loanId = request.loanId();

        Semaphore bulkhead = tenantBulkheads.computeIfAbsent(
                tenantId,
                ignored -> new Semaphore(policy.maxConcurrentWorkersPerTenant(), true)
        );
        if (!bulkhead.tryAcquire()) {
            recordRejectedEvent(
                    request,
                    RepaymentConcurrencyConflictReason.TENANT_CONCURRENCY_QUOTA_EXCEEDED,
                    -1L,
                    ZERO,
                    ZERO
            );
            throw new RepaymentConcurrencyException(
                    RepaymentConcurrencyConflictReason.TENANT_CONCURRENCY_QUOTA_EXCEEDED,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    -1L,
                    "Tenant repayment concurrency quota exceeded (max=" + policy.maxConcurrentWorkersPerTenant() + ")"
            );
        }

        try {
            ReentrantLock loanLock = loanLocks.computeIfAbsent(
                    compositeKey(tenantId, loanId),
                    ignored -> new ReentrantLock(true)
            );
            boolean acquired;
            try {
                acquired = loanLock.tryLock(policy.lockAcquisitionTimeoutMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                acquired = false;
            }
            if (!acquired) {
                recordRejectedEvent(
                        request,
                        RepaymentConcurrencyConflictReason.LOCK_ACQUISITION_TIMEOUT,
                        -1L,
                        ZERO,
                        ZERO
                );
                throw new RepaymentConcurrencyException(
                        RepaymentConcurrencyConflictReason.LOCK_ACQUISITION_TIMEOUT,
                        tenantId,
                        loanId,
                        request.idempotencyKey(),
                        -1L,
                        "Timed out acquiring repayment reconciliation lock for loan " + loanId
                );
            }

            try {
                if (inLockHook != null) {
                    inLockHook.run();
                }
                return executeInsideLoanLock(request);
            } finally {
                loanLock.unlock();
            }
        } finally {
            bulkhead.release();
        }
    }

    @Transactional(readOnly = true)
    public RepaymentConcurrencyReport verifyConcurrencyAndReconcile(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");

        RepaymentAuditVerificationReport ledgerReport = auditService.verifyAuditTrailAndReconcile(tenantId, loanId);
        List<RepaymentConcurrencyEvent> events = concurrencyStore.findEvents(tenantId, loanId);

        int primaryExecutions = 0;
        int idempotentReplays = 0;
        int rejectedConflicts = 0;
        for (RepaymentConcurrencyEvent event : events) {
            if (RepaymentConcurrencyOutcome.EXECUTED_PRIMARY.name().equals(event.outcomeCode())) {
                primaryExecutions++;
            } else if (RepaymentConcurrencyOutcome.REPLAYED_IDEMPOTENT.name().equals(event.outcomeCode())) {
                idempotentReplays++;
            } else {
                rejectedConflicts++;
            }
        }

        long highestFencingToken = concurrencyStore.findLease(tenantId, loanId)
                .map(RepaymentConcurrencyLease::fencingToken)
                .orElse(0L);

        boolean concurrencySafe = ledgerReport.chainIntact()
                && ledgerReport.reconciled()
                && ledgerReport.scheduleBalanced()
                && ledgerReport.principalVariance().signum() == 0
                && ledgerReport.interestVariance().signum() == 0
                && primaryExecutions >= 1
                && highestFencingToken >= 1L;

        return new RepaymentConcurrencyReport(
                tenantId,
                loanId,
                highestFencingToken,
                primaryExecutions,
                idempotentReplays,
                rejectedConflicts,
                ledgerReport,
                ledgerReport.principalVariance(),
                ledgerReport.interestVariance(),
                ledgerReport.scheduleBalanced(),
                concurrencySafe
        );
    }

    @Transactional(readOnly = true)
    public List<RepaymentConcurrencyEvent> findConcurrencyEvents(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        return concurrencyStore.findEvents(tenantId, loanId);
    }

    @Transactional(readOnly = true)
    public Optional<RepaymentConcurrencyLease> findActiveLease(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        return concurrencyStore.findLease(tenantId, loanId);
    }

    @Transactional(readOnly = true)
    public List<RepaymentConcurrencyOutboxEvent> findOutboxEvents(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return concurrencyStore.findOutboxEvents(tenantId);
    }

    private RepaymentConcurrencyReceipt executeInsideLoanLock(RepaymentAuditRequest request) {
        UUID tenantId = request.tenantId();
        UUID loanId = request.loanId();

        if (!policy.allowedActorRoles().contains(request.actorRole())) {
            recordRejectedEvent(
                    request,
                    RepaymentConcurrencyConflictReason.DISALLOWED_ACTOR_ROLE,
                    -1L,
                    ZERO,
                    ZERO
            );
            throw new RepaymentConcurrencyException(
                    RepaymentConcurrencyConflictReason.DISALLOWED_ACTOR_ROLE,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    -1L,
                    "Actor role is not authorized for repayment concurrency guard: " + request.actorRole()
            );
        }

        Optional<RepaymentAuditLedgerState> optionalLoan = auditStore.findLoan(tenantId, loanId);
        if (optionalLoan.isEmpty()) {
            if (auditStore.existsLoanInAnyTenant(loanId)) {
                recordRejectedEvent(
                        request,
                        RepaymentConcurrencyConflictReason.CROSS_TENANT_ACCESS_DENIED,
                        -1L,
                        ZERO,
                        ZERO
                );
                throw new RepaymentConcurrencyException(
                        RepaymentConcurrencyConflictReason.CROSS_TENANT_ACCESS_DENIED,
                        tenantId,
                        loanId,
                        request.idempotencyKey(),
                        -1L,
                        "Cross-tenant repayment access denied for loan " + loanId
                );
            }
            throw new IllegalArgumentException("Loan not found: " + loanId);
        }

        RepaymentAuditLedgerState loan = optionalLoan.get();
        if (!loan.currency().equals(request.currency())) {
            recordRejectedEvent(
                    request,
                    RepaymentConcurrencyConflictReason.CURRENCY_MISMATCH,
                    loan.version(),
                    loan.remainingPrincipal(),
                    loan.remainingInterestTotal()
            );
            throw new RepaymentConcurrencyException(
                    RepaymentConcurrencyConflictReason.CURRENCY_MISMATCH,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    loan.version(),
                    "Requested currency " + request.currency() + " does not match loan currency " + loan.currency()
            );
        }

        Optional<StoredRepaymentAuditIdempotency> existingIdem =
                auditStore.findIdempotency(tenantId, request.idempotencyKey());
        if (existingIdem.isPresent()) {
            return handleIdempotentReplay(request, loan);
        }

        if (loan.status() == RepaymentLedgerStatus.PAID_OFF) {
            recordRejectedEvent(
                    request,
                    RepaymentConcurrencyConflictReason.LOAN_ALREADY_PAID_OFF,
                    loan.version(),
                    loan.remainingPrincipal(),
                    loan.remainingInterestTotal()
            );
            throw new RepaymentConcurrencyException(
                    RepaymentConcurrencyConflictReason.LOAN_ALREADY_PAID_OFF,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    loan.version(),
                    "Loan is already PAID_OFF; subsequent repayments are rejected"
            );
        }

        if (loan.version() != request.expectedVersion()) {
            recordRejectedEvent(
                    request,
                    RepaymentConcurrencyConflictReason.STALE_OPTIMISTIC_VERSION,
                    loan.version(),
                    loan.remainingPrincipal(),
                    loan.remainingInterestTotal()
            );
            throw new RepaymentConcurrencyException(
                    RepaymentConcurrencyConflictReason.STALE_OPTIMISTIC_VERSION,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    loan.version(),
                    "Stale loan repayment ledger version: expected "
                            + request.expectedVersion() + " but observed " + loan.version()
            );
        }

        Optional<String> drift = checkPreRepaymentBalanceInvariants(loan);
        if (drift.isPresent()) {
            recordRejectedEvent(
                    request,
                    RepaymentConcurrencyConflictReason.PRE_REPAYMENT_BALANCE_DRIFT,
                    loan.version(),
                    loan.remainingPrincipal(),
                    loan.remainingInterestTotal()
            );
            throw new RepaymentConcurrencyException(
                    RepaymentConcurrencyConflictReason.PRE_REPAYMENT_BALANCE_DRIFT,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    loan.version(),
                    "Pre-repayment principal-interest balance drift detected: " + drift.get()
            );
        }

        BigDecimal payment = scale(request.paymentAmount());
        BigDecimal payoffRemaining = loan.totalPayoffRemaining();
        if (payment.compareTo(payoffRemaining) > 0) {
            recordRejectedEvent(
                    request,
                    RepaymentConcurrencyConflictReason.OVERPAYMENT_EXCEEDS_PAYOFF,
                    loan.version(),
                    loan.remainingPrincipal(),
                    loan.remainingInterestTotal()
            );
            throw new RepaymentConcurrencyException(
                    RepaymentConcurrencyConflictReason.OVERPAYMENT_EXCEEDS_PAYOFF,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    loan.version(),
                    "Payment " + payment + " exceeds remaining payoff " + payoffRemaining
            );
        }

        try {
            RepaymentAuditReceipt auditReceipt = auditService.recordAndApplyRepayment(request);
            return commitConcurrencyRecord(
                    request,
                    auditReceipt,
                    RepaymentConcurrencyOutcome.EXECUTED_PRIMARY,
                    auditReceipt.principalApplied(),
                    auditReceipt.interestApplied()
            );
        } catch (OptimisticLockingFailureException ex) {
            recordRejectedEvent(
                    request,
                    RepaymentConcurrencyConflictReason.STALE_OPTIMISTIC_VERSION,
                    loan.version(),
                    loan.remainingPrincipal(),
                    loan.remainingInterestTotal()
            );
            throw new RepaymentConcurrencyException(
                    RepaymentConcurrencyConflictReason.STALE_OPTIMISTIC_VERSION,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    loan.version(),
                    ex.getMessage() != null ? ex.getMessage() : "Optimistic locking conflict"
            );
        } catch (RepaymentBalanceDriftException ex) {
            RepaymentConcurrencyConflictReason reason = mapDriftReason(ex.errorCode());
            recordRejectedEvent(
                    request,
                    reason,
                    loan.version(),
                    loan.remainingPrincipal(),
                    loan.remainingInterestTotal()
            );
            throw new RepaymentConcurrencyException(
                    reason,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    loan.version(),
                    ex.getMessage()
            );
        } catch (RepaymentAuditConflictException ex) {
            recordRejectedEvent(
                    request,
                    RepaymentConcurrencyConflictReason.IDEMPOTENCY_PAYLOAD_CONFLICT,
                    loan.version(),
                    loan.remainingPrincipal(),
                    loan.remainingInterestTotal()
            );
            throw new RepaymentConcurrencyException(
                    RepaymentConcurrencyConflictReason.IDEMPOTENCY_PAYLOAD_CONFLICT,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    loan.version(),
                    ex.getMessage()
            );
        }
    }

    private RepaymentConcurrencyReceipt handleIdempotentReplay(
            RepaymentAuditRequest request,
            RepaymentAuditLedgerState loan
    ) {
        try {
            RepaymentAuditReceipt auditReceipt = auditService.recordAndApplyRepayment(request);
            return commitConcurrencyRecord(
                    request,
                    auditReceipt,
                    RepaymentConcurrencyOutcome.REPLAYED_IDEMPOTENT,
                    ZERO,
                    ZERO
            );
        } catch (RepaymentAuditConflictException ex) {
            recordRejectedEvent(
                    request,
                    RepaymentConcurrencyConflictReason.IDEMPOTENCY_PAYLOAD_CONFLICT,
                    loan.version(),
                    loan.remainingPrincipal(),
                    loan.remainingInterestTotal()
            );
            throw new RepaymentConcurrencyException(
                    RepaymentConcurrencyConflictReason.IDEMPOTENCY_PAYLOAD_CONFLICT,
                    request.tenantId(),
                    request.loanId(),
                    request.idempotencyKey(),
                    loan.version(),
                    ex.getMessage()
            );
        }
    }

    private RepaymentConcurrencyReceipt commitConcurrencyRecord(
            RepaymentAuditRequest request,
            RepaymentAuditReceipt auditReceipt,
            RepaymentConcurrencyOutcome outcome,
            BigDecimal appliedPrincipalForEvent,
            BigDecimal appliedInterestForEvent
    ) {
        Instant now = Instant.now(clock);
        RepaymentConcurrencyLease nextLease = advanceLease(
                request.tenantId(),
                request.loanId(),
                request.correlationId(),
                now
        );
        long fencingToken = nextLease.fencingToken();

        RepaymentConcurrencyEvent event = new RepaymentConcurrencyEvent(
                UUID.randomUUID(),
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                outcome.name(),
                fencingToken,
                request.expectedVersion(),
                auditReceipt.newVersion(),
                scale(request.paymentAmount()),
                scale(appliedPrincipalForEvent),
                scale(appliedInterestForEvent),
                scale(auditReceipt.remainingPrincipalAfter()),
                scale(auditReceipt.remainingInterestAfter()),
                request.actorRole(),
                request.correlationId(),
                now
        );
        concurrencyStore.appendEvent(event);

        RepaymentConcurrencyOutboxEvent outboxEvent = new RepaymentConcurrencyOutboxEvent(
                UUID.randomUUID(),
                request.tenantId(),
                request.loanId(),
                auditReceipt.repaymentId(),
                request.idempotencyKey(),
                RepaymentConcurrencyOutboxEvent.EVENT_TYPE,
                outcome.name(),
                fencingToken,
                auditReceipt.newVersion(),
                scale(appliedPrincipalForEvent),
                scale(appliedInterestForEvent),
                scale(auditReceipt.remainingPrincipalAfter()),
                scale(auditReceipt.remainingInterestAfter()),
                request.correlationId(),
                now
        );
        concurrencyStore.appendOutboxEvent(outboxEvent);

        return new RepaymentConcurrencyReceipt(auditReceipt, outcome, fencingToken, outboxEvent);
    }

    private RepaymentConcurrencyLease advanceLease(
            UUID tenantId,
            UUID loanId,
            String correlationId,
            Instant now
    ) {
        Optional<RepaymentConcurrencyLease> existing = concurrencyStore.findLease(tenantId, loanId);
        UUID leaseId = existing.map(RepaymentConcurrencyLease::id).orElseGet(UUID::randomUUID);
        long nextToken = existing.map(l -> l.fencingToken() + 1L).orElse(1L);
        long nextVersion = existing.map(l -> l.version() + 1L).orElse(0L);
        RepaymentConcurrencyLease lease = new RepaymentConcurrencyLease(
                leaseId,
                tenantId,
                loanId,
                nextToken,
                correlationId,
                now,
                now.plusSeconds(policy.leaseDurationSeconds()),
                nextVersion
        );
        return concurrencyStore.saveLease(lease);
    }

    private void recordRejectedEvent(
            RepaymentAuditRequest request,
            RepaymentConcurrencyConflictReason reason,
            long observedVersion,
            BigDecimal remainingPrincipal,
            BigDecimal remainingInterest
    ) {
        RepaymentConcurrencyEvent event = new RepaymentConcurrencyEvent(
                UUID.randomUUID(),
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                reason.name(),
                0L,
                request.expectedVersion(),
                observedVersion,
                scale(request.paymentAmount()),
                ZERO,
                ZERO,
                scale(remainingPrincipal),
                scale(remainingInterest),
                request.actorRole(),
                request.correlationId(),
                Instant.now(clock)
        );
        concurrencyStore.appendEvent(event);
    }

    private void validateRequestBounds(RepaymentAuditRequest request) {
        if (request.idempotencyKey().length() > policy.maxIdempotencyKeyLength()) {
            throw new IllegalArgumentException(
                    "idempotencyKey exceeds maximum length " + policy.maxIdempotencyKeyLength()
            );
        }
        if (request.correlationId().length() > policy.maxCorrelationIdLength()) {
            throw new IllegalArgumentException(
                    "correlationId exceeds maximum length " + policy.maxCorrelationIdLength()
            );
        }
    }

    private static Optional<String> checkPreRepaymentBalanceInvariants(RepaymentAuditLedgerState loan) {
        if (loan.installments().isEmpty()) {
            return Optional.of("Repayment schedule must contain at least one installment");
        }
        BigDecimal scheduledPrincipalSum = ZERO;
        BigDecimal remainingPrincipalSum = ZERO;
        BigDecimal scheduledInterestSum = ZERO;
        for (RepaymentScheduleInstallment inst : loan.installments()) {
            if (inst.remainingPrincipal().signum() < 0 || inst.remainingInterest().signum() < 0) {
                return Optional.of("Installment " + inst.installmentNumber() + " has negative remaining balance");
            }
            scheduledPrincipalSum = scale(scheduledPrincipalSum.add(inst.scheduledPrincipal()));
            remainingPrincipalSum = scale(remainingPrincipalSum.add(inst.remainingPrincipal()));
            scheduledInterestSum = scale(scheduledInterestSum.add(inst.scheduledInterest()));
        }
        if (scheduledPrincipalSum.compareTo(loan.originalPrincipal()) != 0) {
            return Optional.of("Scheduled principal sum " + scheduledPrincipalSum
                    + " does not match originalPrincipal " + loan.originalPrincipal());
        }
        if (remainingPrincipalSum.compareTo(loan.remainingPrincipal()) != 0) {
            return Optional.of("Schedule remaining principal sum " + remainingPrincipalSum
                    + " does not match ledger remainingPrincipal " + loan.remainingPrincipal());
        }
        BigDecimal principalConservation = scale(loan.totalPrincipalPaid().add(loan.remainingPrincipal()));
        if (principalConservation.compareTo(loan.originalPrincipal()) != 0) {
            return Optional.of("Principal conservation drift: paid+remaining=" + principalConservation
                    + " != original=" + loan.originalPrincipal());
        }
        if (scheduledInterestSum.compareTo(loan.totalInterestAccrued()) != 0) {
            return Optional.of("Scheduled interest sum " + scheduledInterestSum
                    + " does not match totalInterestAccrued " + loan.totalInterestAccrued());
        }
        BigDecimal interestConservation = scale(loan.totalInterestPaid().add(loan.remainingInterestTotal()));
        if (interestConservation.compareTo(loan.totalInterestAccrued()) != 0) {
            return Optional.of("Interest conservation drift: paid+remaining=" + interestConservation
                    + " != accrued=" + loan.totalInterestAccrued());
        }
        return Optional.empty();
    }

    private static RepaymentConcurrencyConflictReason mapDriftReason(String errorCode) {
        if ("OVERPAYMENT_EXCEEDS_PAYOFF".equals(errorCode)) {
            return RepaymentConcurrencyConflictReason.OVERPAYMENT_EXCEEDS_PAYOFF;
        }
        if ("LOAN_ALREADY_PAID_OFF".equals(errorCode)) {
            return RepaymentConcurrencyConflictReason.LOAN_ALREADY_PAID_OFF;
        }
        return RepaymentConcurrencyConflictReason.PRE_REPAYMENT_BALANCE_DRIFT;
    }

    private static BigDecimal scale(BigDecimal value) {
        return value.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);
    }

    private static String compositeKey(UUID tenantId, UUID loanId) {
        return tenantId + ":" + loanId;
    }
}
