package com.loanmanagement.runtime.disbursement.concurrencyguard;

import com.loanmanagement.runtime.disbursement.audit.AuditChainVerificationReport;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditConflictException;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditLedgerState;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditReceipt;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditRequest;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditStore;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditTrailService;
import com.loanmanagement.runtime.disbursement.audit.StoredAuditIdempotency;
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
 * Single-domain BIAN loan disbursement concurrency control service.
 * Enforces store-backed fencing-token leases with expired-lease takeover, split-brain
 * stale fencing-token rejection, per-tenant fair concurrency bulkheads, per-(tenant, loan)
 * fair serialization, optimistic locking, thundering-herd idempotent coalescing,
 * transactional outbox emission, and fail-closed ledger reconciliation.
 */
public class DisbursementConcurrencyControlService {

    private static final int MONEY_SCALE = 2;

    private final DisbursementAuditStore auditStore;
    private final DisbursementConcurrencyControlStore controlStore;
    private final DisbursementAuditTrailService auditTrailService;
    private final DisbursementConcurrencyControlPolicy policy;
    private final Clock clock;

    private final Map<UUID, Semaphore> tenantBulkheads = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> loanLocks = new ConcurrentHashMap<>();

    public DisbursementConcurrencyControlService(
            DisbursementAuditStore auditStore,
            DisbursementConcurrencyControlStore controlStore,
            Clock clock
    ) {
        this(auditStore, controlStore, DisbursementConcurrencyControlPolicy.defaultPolicy(), clock);
    }

    public DisbursementConcurrencyControlService(
            DisbursementAuditStore auditStore,
            DisbursementConcurrencyControlStore controlStore,
            DisbursementConcurrencyControlPolicy policy,
            Clock clock
    ) {
        this.auditStore = Objects.requireNonNull(auditStore, "auditStore must not be null");
        this.controlStore = Objects.requireNonNull(controlStore, "controlStore must not be null");
        this.policy = Objects.requireNonNull(policy, "policy must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.auditTrailService = new DisbursementAuditTrailService(auditStore, clock);
    }

    @Transactional(rollbackFor = Exception.class)
    public DisbursementConcurrencyControlReceipt executeDisbursement(DisbursementAuditRequest request) {
        return executeDisbursementWithHook(request, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public DisbursementConcurrencyControlReceipt executeDisbursementWithHook(
            DisbursementAuditRequest request,
            Runnable inLockHook
    ) {
        Objects.requireNonNull(request, "request must not be null");
        validatePolicyPreFlight(request);

        return executeWithinBulkheadAndLoanLock(request, () -> {
            if (inLockHook != null) {
                inLockHook.run();
            }
            return executeGuardedDisbursement(request);
        });
    }

    @Transactional(rollbackFor = Exception.class)
    public DisbursementConcurrencyControlReceipt commitWithExplicitFencingToken(
            DisbursementAuditRequest request,
            long suppliedFencingToken
    ) {
        Objects.requireNonNull(request, "request must not be null");
        validatePolicyPreFlight(request);

        return executeWithinBulkheadAndLoanLock(request, () -> {
            UUID tenantId = request.tenantId();
            UUID loanId = request.loanId();
            Instant now = Instant.now(clock);
            long highest = controlStore.currentHighestFencingToken(tenantId, loanId);
            Optional<DisbursementLeaseRecord> currentLease = controlStore.findLease(tenantId, loanId);
            long observedVersion = auditStore.findLoan(tenantId, loanId)
                    .map(DisbursementAuditLedgerState::version)
                    .orElse(-1L);

            boolean tokenValid = suppliedFencingToken >= 1L
                    && suppliedFencingToken == highest
                    && currentLease.isPresent()
                    && currentLease.get().state() == DisbursementLeaseState.ACTIVE
                    && currentLease.get().fencingToken() == suppliedFencingToken
                    && !currentLease.get().isExpiredAt(now);

            if (!tokenValid) {
                recordJournal(
                        request,
                        DisbursementConcurrencyViolationReason.STALE_FENCING_TOKEN.name(),
                        Math.max(0L, suppliedFencingToken),
                        observedVersion
                );
                throw new DisbursementConcurrencyControlException(
                        DisbursementConcurrencyViolationReason.STALE_FENCING_TOKEN,
                        tenantId,
                        loanId,
                        request.idempotencyKey(),
                        observedVersion,
                        highest,
                        "Stale or inactive fencing token " + suppliedFencingToken
                                + " (current highest=" + highest + ") for loan " + loanId
                );
            }

            try {
                return executeWithHeldLease(request, suppliedFencingToken, false);
            } finally {
                controlStore.releaseLease(tenantId, loanId, suppliedFencingToken, Instant.now(clock));
            }
        });
    }

    @Transactional(readOnly = true)
    public DisbursementConcurrencyVerificationReport verifyConcurrentReconciliation(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");

        AuditChainVerificationReport ledgerReport = auditTrailService.verifyAuditTrailAndReconcile(tenantId, loanId);
        List<DisbursementConcurrencyJournalEntry> journal = controlStore.findJournalEntries(tenantId, loanId);

        int primaryExecutions = 0;
        int idempotentReplays = 0;
        int rejectedConflicts = 0;
        int leaseTakeovers = 0;
        for (DisbursementConcurrencyJournalEntry entry : journal) {
            if (DisbursementConcurrencyControlOutcome.EXECUTED_PRIMARY.name().equals(entry.outcomeCode())) {
                primaryExecutions++;
            } else if (DisbursementConcurrencyControlOutcome.REPLAYED_IDEMPOTENT.name().equals(entry.outcomeCode())) {
                idempotentReplays++;
            } else if (DisbursementConcurrencyJournalEntry.OUTCOME_LEASE_TAKEN_OVER.equals(entry.outcomeCode())) {
                leaseTakeovers++;
            } else {
                rejectedConflicts++;
            }
        }

        long highestFencingToken = controlStore.currentHighestFencingToken(tenantId, loanId);
        boolean activeLeaseHeld = controlStore.findLease(tenantId, loanId)
                .map(lease -> lease.state() == DisbursementLeaseState.ACTIVE)
                .orElse(false);

        boolean concurrencySafe = ledgerReport.chainIntact()
                && ledgerReport.reconciled()
                && primaryExecutions == 1
                && highestFencingToken >= 1L
                && !activeLeaseHeld;

        return new DisbursementConcurrencyVerificationReport(
                tenantId,
                loanId,
                highestFencingToken,
                primaryExecutions,
                idempotentReplays,
                rejectedConflicts,
                leaseTakeovers,
                activeLeaseHeld,
                ledgerReport,
                concurrencySafe
        );
    }

    @Transactional(readOnly = true)
    public List<DisbursementConcurrencyJournalEntry> findJournalEntries(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        return controlStore.findJournalEntries(tenantId, loanId);
    }

    @Transactional(readOnly = true)
    public List<DisbursementConcurrencyOutboxEvent> findOutboxEvents(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return controlStore.findOutboxEvents(tenantId);
    }

    private DisbursementConcurrencyControlReceipt executeWithinBulkheadAndLoanLock(
            DisbursementAuditRequest request,
            GuardedSupplier supplier
    ) {
        UUID tenantId = request.tenantId();
        UUID loanId = request.loanId();

        Semaphore bulkhead = tenantBulkheads.computeIfAbsent(
                tenantId,
                ignored -> new Semaphore(policy.maxConcurrentWorkersPerTenant(), true)
        );
        if (!bulkhead.tryAcquire()) {
            long highest = controlStore.currentHighestFencingToken(tenantId, loanId);
            recordJournal(
                    request,
                    DisbursementConcurrencyViolationReason.TENANT_CONCURRENCY_QUOTA_EXCEEDED.name(),
                    0L,
                    -1L
            );
            throw new DisbursementConcurrencyControlException(
                    DisbursementConcurrencyViolationReason.TENANT_CONCURRENCY_QUOTA_EXCEEDED,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    -1L,
                    highest,
                    "Tenant concurrency quota exceeded (max=" + policy.maxConcurrentWorkersPerTenant() + ")"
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
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                acquired = false;
            }
            if (!acquired) {
                long highest = controlStore.currentHighestFencingToken(tenantId, loanId);
                recordJournal(
                        request,
                        DisbursementConcurrencyViolationReason.LEASE_ACQUISITION_TIMEOUT.name(),
                        0L,
                        -1L
                );
                throw new DisbursementConcurrencyControlException(
                        DisbursementConcurrencyViolationReason.LEASE_ACQUISITION_TIMEOUT,
                        tenantId,
                        loanId,
                        request.idempotencyKey(),
                        -1L,
                        highest,
                        "Timed out acquiring disbursement concurrency lock for loan " + loanId
                );
            }

            try {
                return supplier.get();
            } finally {
                loanLock.unlock();
            }
        } finally {
            bulkhead.release();
        }
    }

    private DisbursementConcurrencyControlReceipt executeGuardedDisbursement(DisbursementAuditRequest request) {
        UUID tenantId = request.tenantId();
        UUID loanId = request.loanId();

        DisbursementAuditLedgerState loan = loadLoanOrFailClosed(request);
        Optional<StoredAuditIdempotency> existingIdem = auditStore.findIdempotency(tenantId, request.idempotencyKey());
        if (existingIdem.isPresent()) {
            DisbursementAuditReceipt original = existingIdem.get().originalReceipt();
            if (!matchesOriginalPayload(original, request)) {
                long highest = controlStore.currentHighestFencingToken(tenantId, loanId);
                recordJournal(
                        request,
                        DisbursementConcurrencyViolationReason.IDEMPOTENCY_PAYLOAD_CONFLICT.name(),
                        0L,
                        loan.version()
                );
                throw new DisbursementConcurrencyControlException(
                        DisbursementConcurrencyViolationReason.IDEMPOTENCY_PAYLOAD_CONFLICT,
                        tenantId,
                        loanId,
                        request.idempotencyKey(),
                        loan.version(),
                        highest,
                        "Idempotency key reused with conflicting payload: " + request.idempotencyKey()
                );
            }

            Instant now = Instant.now(clock);
            DisbursementConcurrencyControlStore.LeaseAcquisition acquisition = controlStore.acquireOrSupersedeLease(
                    tenantId,
                    loanId,
                    request.correlationId(),
                    now,
                    now.plusSeconds(policy.leaseTtlSeconds())
            );
            long fencingToken = acquisition.lease().fencingToken();
            try {
                if (acquisition.takenOver()) {
                    recordJournal(
                            request,
                            DisbursementConcurrencyJournalEntry.OUTCOME_LEASE_TAKEN_OVER,
                            fencingToken,
                            loan.version()
                    );
                }
                return executeReplayWithHeldLease(request, loan, fencingToken, acquisition.takenOver());
            } finally {
                controlStore.releaseLease(tenantId, loanId, fencingToken, Instant.now(clock));
            }
        }

        validateNewDisbursementPreFlight(request, loan);

        Instant now = Instant.now(clock);
        DisbursementConcurrencyControlStore.LeaseAcquisition acquisition = controlStore.acquireOrSupersedeLease(
                tenantId,
                loanId,
                request.correlationId(),
                now,
                now.plusSeconds(policy.leaseTtlSeconds())
        );
        long fencingToken = acquisition.lease().fencingToken();
        try {
            if (acquisition.takenOver()) {
                recordJournal(
                        request,
                        DisbursementConcurrencyJournalEntry.OUTCOME_LEASE_TAKEN_OVER,
                        fencingToken,
                        loan.version()
                );
            }
            return executeWithHeldLease(request, fencingToken, acquisition.takenOver());
        } finally {
            controlStore.releaseLease(tenantId, loanId, fencingToken, Instant.now(clock));
        }
    }

    private DisbursementConcurrencyControlReceipt executeReplayWithHeldLease(
            DisbursementAuditRequest request,
            DisbursementAuditLedgerState loan,
            long fencingToken,
            boolean leaseTakenOver
    ) {
        try {
            DisbursementAuditReceipt auditReceipt = auditTrailService.recordAndExecuteDisbursement(request);
            recordJournal(
                    request,
                    DisbursementConcurrencyControlOutcome.REPLAYED_IDEMPOTENT.name(),
                    fencingToken,
                    auditReceipt.newVersion()
            );
            DisbursementConcurrencyOutboxEvent outboxEvent = recordOutbox(
                    request,
                    auditReceipt.disbursementId(),
                    fencingToken,
                    DisbursementConcurrencyControlOutcome.REPLAYED_IDEMPOTENT
            );
            return new DisbursementConcurrencyControlReceipt(
                    auditReceipt,
                    DisbursementConcurrencyControlOutcome.REPLAYED_IDEMPOTENT,
                    fencingToken,
                    leaseTakenOver,
                    outboxEvent
            );
        } catch (DisbursementAuditConflictException ex) {
            recordJournal(
                    request,
                    DisbursementConcurrencyViolationReason.IDEMPOTENCY_PAYLOAD_CONFLICT.name(),
                    0L,
                    loan.version()
            );
            throw new DisbursementConcurrencyControlException(
                    DisbursementConcurrencyViolationReason.IDEMPOTENCY_PAYLOAD_CONFLICT,
                    request.tenantId(),
                    request.loanId(),
                    request.idempotencyKey(),
                    loan.version(),
                    fencingToken,
                    ex.getMessage()
            );
        }
    }

    private DisbursementConcurrencyControlReceipt executeWithHeldLease(
            DisbursementAuditRequest request,
            long fencingToken,
            boolean leaseTakenOver
    ) {
        DisbursementAuditLedgerState loan = loadLoanOrFailClosed(request);
        validateNewDisbursementPreFlight(request, loan);

        try {
            DisbursementAuditReceipt auditReceipt = auditTrailService.recordAndExecuteDisbursement(request);
            recordJournal(
                    request,
                    DisbursementConcurrencyControlOutcome.EXECUTED_PRIMARY.name(),
                    fencingToken,
                    auditReceipt.newVersion()
            );
            DisbursementConcurrencyOutboxEvent outboxEvent = recordOutbox(
                    request,
                    auditReceipt.disbursementId(),
                    fencingToken,
                    DisbursementConcurrencyControlOutcome.EXECUTED_PRIMARY
            );
            return new DisbursementConcurrencyControlReceipt(
                    auditReceipt,
                    DisbursementConcurrencyControlOutcome.EXECUTED_PRIMARY,
                    fencingToken,
                    leaseTakenOver,
                    outboxEvent
            );
        } catch (OptimisticLockingFailureException ex) {
            recordJournal(
                    request,
                    DisbursementConcurrencyViolationReason.STALE_OPTIMISTIC_VERSION.name(),
                    0L,
                    loan.version()
            );
            throw new DisbursementConcurrencyControlException(
                    DisbursementConcurrencyViolationReason.STALE_OPTIMISTIC_VERSION,
                    request.tenantId(),
                    request.loanId(),
                    request.idempotencyKey(),
                    loan.version(),
                    fencingToken,
                    ex.getMessage()
            );
        }
    }

    private DisbursementAuditLedgerState loadLoanOrFailClosed(DisbursementAuditRequest request) {
        UUID tenantId = request.tenantId();
        UUID loanId = request.loanId();
        Optional<DisbursementAuditLedgerState> optionalLoan = auditStore.findLoan(tenantId, loanId);
        if (optionalLoan.isPresent()) {
            return optionalLoan.get();
        }
        if (auditStore.existsLoanInAnyTenant(loanId)) {
            long highest = controlStore.currentHighestFencingToken(tenantId, loanId);
            recordJournal(
                    request,
                    DisbursementConcurrencyViolationReason.CROSS_TENANT_ACCESS_DENIED.name(),
                    0L,
                    -1L
            );
            throw new DisbursementConcurrencyControlException(
                    DisbursementConcurrencyViolationReason.CROSS_TENANT_ACCESS_DENIED,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    -1L,
                    highest,
                    "Cross-tenant disbursement access denied for loan " + loanId
            );
        }
        throw new IllegalArgumentException("Loan not found: " + loanId);
    }

    private void validatePolicyPreFlight(DisbursementAuditRequest request) {
        if (!policy.isRoleAllowed(request.actorRole())) {
            throw new SecurityException("Actor role is not permitted for disbursement concurrency control: "
                    + request.actorRole());
        }
        if (request.idempotencyKey().length() > policy.maxIdempotencyKeyLength()) {
            throw new IllegalArgumentException(
                    "idempotencyKey exceeds policy limit of " + policy.maxIdempotencyKeyLength());
        }
        if (request.correlationId().length() > policy.maxCorrelationIdLength()) {
            throw new IllegalArgumentException(
                    "correlationId exceeds policy limit of " + policy.maxCorrelationIdLength());
        }
    }

    private void validateNewDisbursementPreFlight(
            DisbursementAuditRequest request,
            DisbursementAuditLedgerState loan
    ) {
        UUID tenantId = request.tenantId();
        UUID loanId = request.loanId();
        long highest = controlStore.currentHighestFencingToken(tenantId, loanId);

        if (loan.disbursed()) {
            recordJournal(
                    request,
                    DisbursementConcurrencyViolationReason.ALREADY_DISBURSED_DIFFERENT_KEY.name(),
                    0L,
                    loan.version()
            );
            throw new DisbursementConcurrencyControlException(
                    DisbursementConcurrencyViolationReason.ALREADY_DISBURSED_DIFFERENT_KEY,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    loan.version(),
                    highest,
                    "Loan already disbursed under a different idempotency key: " + loanId
            );
        }

        if (!loan.currency().equals(request.currency())) {
            recordJournal(
                    request,
                    DisbursementConcurrencyViolationReason.CURRENCY_MISMATCH.name(),
                    0L,
                    loan.version()
            );
            throw new DisbursementConcurrencyControlException(
                    DisbursementConcurrencyViolationReason.CURRENCY_MISMATCH,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    loan.version(),
                    highest,
                    "Requested currency " + request.currency() + " does not match loan currency " + loan.currency()
            );
        }

        BigDecimal requestedPrincipal = scale(request.principalAmount());
        BigDecimal approvedPrincipal = scale(loan.approvedPrincipal());
        if (requestedPrincipal.compareTo(approvedPrincipal) != 0) {
            recordJournal(
                    request,
                    DisbursementConcurrencyViolationReason.PRINCIPAL_AMOUNT_MISMATCH.name(),
                    0L,
                    loan.version()
            );
            throw new DisbursementConcurrencyControlException(
                    DisbursementConcurrencyViolationReason.PRINCIPAL_AMOUNT_MISMATCH,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    loan.version(),
                    highest,
                    "Requested principal " + requestedPrincipal + " does not match approved principal " + approvedPrincipal
            );
        }

        if (loan.version() != request.expectedVersion()) {
            recordJournal(
                    request,
                    DisbursementConcurrencyViolationReason.STALE_OPTIMISTIC_VERSION.name(),
                    0L,
                    loan.version()
            );
            throw new DisbursementConcurrencyControlException(
                    DisbursementConcurrencyViolationReason.STALE_OPTIMISTIC_VERSION,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    loan.version(),
                    highest,
                    "Stale loan version: expected " + request.expectedVersion() + " but observed " + loan.version()
            );
        }
    }

    private static boolean matchesOriginalPayload(
            DisbursementAuditReceipt original,
            DisbursementAuditRequest request
    ) {
        return original.loanId().equals(request.loanId())
                && original.currency().equals(request.currency())
                && scale(original.principalAmount()).compareTo(scale(request.principalAmount())) == 0;
    }

    private void recordJournal(
            DisbursementAuditRequest request,
            String outcomeCode,
            long fencingToken,
            long observedVersion
    ) {
        controlStore.appendJournalEntry(new DisbursementConcurrencyJournalEntry(
                UUID.randomUUID(),
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                outcomeCode,
                fencingToken,
                request.expectedVersion(),
                observedVersion,
                scale(request.principalAmount()),
                request.currency(),
                request.actorRole(),
                request.correlationId(),
                Instant.now(clock)
        ));
    }

    private DisbursementConcurrencyOutboxEvent recordOutbox(
            DisbursementAuditRequest request,
            UUID disbursementId,
            long fencingToken,
            DisbursementConcurrencyControlOutcome outcome
    ) {
        DisbursementConcurrencyOutboxEvent event = new DisbursementConcurrencyOutboxEvent(
                UUID.randomUUID(),
                request.tenantId(),
                request.loanId(),
                disbursementId,
                request.idempotencyKey(),
                fencingToken,
                outcome.name(),
                scale(request.principalAmount()),
                request.currency(),
                DisbursementConcurrencyOutboxEvent.EVENT_TYPE,
                Instant.now(clock)
        );
        controlStore.appendOutboxEvent(event);
        return event;
    }

    private static BigDecimal scale(BigDecimal amount) {
        return amount.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);
    }

    private static String compositeKey(UUID tenantId, UUID loanId) {
        return tenantId + ":" + loanId;
    }

    @FunctionalInterface
    private interface GuardedSupplier {
        DisbursementConcurrencyControlReceipt get();
    }
}
