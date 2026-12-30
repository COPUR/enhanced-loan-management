package com.loanmanagement.runtime.disbursement.concurrency;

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

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Single-domain BIAN loan disbursement concurrency guard service.
 * Enforces per-tenant concurrency bulkheads, per-(tenant, loan) fair locking with monotonic
 * fencing tokens, optimistic locking, idempotent thundering-herd coalescing, fail-closed
 * conflict detection, and tamper-evident ledger reconciliation.
 */
public class DisbursementConcurrencyGuardService {

    private final DisbursementAuditStore store;
    private final DisbursementAuditTrailService auditTrailService;
    private final DisbursementConcurrencyPolicy policy;
    private final Clock clock;

    private final Map<UUID, Semaphore> tenantBulkheads = new ConcurrentHashMap<>();
    private final Map<String, ReentrantLock> loanLocks = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> fencingTokensByLoan = new ConcurrentHashMap<>();
    private final Map<String, List<DisbursementConcurrencyEvent>> eventsByLoan = new ConcurrentHashMap<>();

    public DisbursementConcurrencyGuardService(DisbursementAuditStore store, Clock clock) {
        this(store, DisbursementConcurrencyPolicy.defaultPolicy(), clock);
    }

    public DisbursementConcurrencyGuardService(
            DisbursementAuditStore store,
            DisbursementConcurrencyPolicy policy,
            Clock clock
    ) {
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.policy = Objects.requireNonNull(policy, "policy must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.auditTrailService = new DisbursementAuditTrailService(store, clock);
    }

    @Transactional(rollbackFor = Exception.class)
    public DisbursementConcurrencyReceipt executeDisbursementConcurrently(DisbursementAuditRequest request) {
        return executeDisbursementConcurrentlyWithHook(request, null);
    }

    @Transactional(rollbackFor = Exception.class)
    public DisbursementConcurrencyReceipt executeDisbursementConcurrentlyWithHook(
            DisbursementAuditRequest request,
            Runnable inLockHook
    ) {
        Objects.requireNonNull(request, "request must not be null");
        UUID tenantId = request.tenantId();
        UUID loanId = request.loanId();

        Semaphore bulkhead = tenantBulkheads.computeIfAbsent(
                tenantId,
                ignored -> new Semaphore(policy.maxConcurrentWorkersPerTenant(), true)
        );
        if (!bulkhead.tryAcquire()) {
            recordEvent(
                    request,
                    ConcurrencyConflictReason.TENANT_CONCURRENCY_QUOTA_EXCEEDED.name(),
                    0L,
                    -1L
            );
            throw new DisbursementConcurrencyException(
                    ConcurrencyConflictReason.TENANT_CONCURRENCY_QUOTA_EXCEEDED,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    -1L,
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
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                acquired = false;
            }
            if (!acquired) {
                recordEvent(
                        request,
                        ConcurrencyConflictReason.LOCK_ACQUISITION_TIMEOUT.name(),
                        0L,
                        -1L
                );
                throw new DisbursementConcurrencyException(
                        ConcurrencyConflictReason.LOCK_ACQUISITION_TIMEOUT,
                        tenantId,
                        loanId,
                        request.idempotencyKey(),
                        -1L,
                        "Timed out acquiring disbursement lock for loan " + loanId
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
    public DisbursementConcurrencyReport verifyConcurrencyAndReconcile(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");

        AuditChainVerificationReport ledgerReport = auditTrailService.verifyAuditTrailAndReconcile(tenantId, loanId);
        List<DisbursementConcurrencyEvent> events = findConcurrencyEvents(tenantId, loanId);

        int primaryExecutions = 0;
        int idempotentReplays = 0;
        int rejectedConflicts = 0;
        for (DisbursementConcurrencyEvent event : events) {
            if (DisbursementConcurrencyOutcome.EXECUTED_PRIMARY.name().equals(event.outcomeCode())) {
                primaryExecutions++;
            } else if (DisbursementConcurrencyOutcome.REPLAYED_IDEMPOTENT.name().equals(event.outcomeCode())) {
                idempotentReplays++;
            } else {
                rejectedConflicts++;
            }
        }

        AtomicLong tokenCounter = fencingTokensByLoan.get(compositeKey(tenantId, loanId));
        long highestFencingToken = tokenCounter == null ? 0L : tokenCounter.get();

        boolean concurrencySafe = ledgerReport.chainIntact()
                && ledgerReport.reconciled()
                && primaryExecutions == 1
                && highestFencingToken >= 1L;

        return new DisbursementConcurrencyReport(
                tenantId,
                loanId,
                highestFencingToken,
                primaryExecutions,
                idempotentReplays,
                rejectedConflicts,
                ledgerReport,
                concurrencySafe
        );
    }

    @Transactional(readOnly = true)
    public List<DisbursementConcurrencyEvent> findConcurrencyEvents(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        List<DisbursementConcurrencyEvent> list = eventsByLoan.get(compositeKey(tenantId, loanId));
        if (list == null) {
            return List.of();
        }
        synchronized (list) {
            return Collections.unmodifiableList(new ArrayList<>(list));
        }
    }

    private DisbursementConcurrencyReceipt executeInsideLoanLock(DisbursementAuditRequest request) {
        UUID tenantId = request.tenantId();
        UUID loanId = request.loanId();

        Optional<DisbursementAuditLedgerState> optionalLoan = store.findLoan(tenantId, loanId);
        if (optionalLoan.isEmpty()) {
            if (store.existsLoanInAnyTenant(loanId)) {
                recordEvent(
                        request,
                        ConcurrencyConflictReason.CROSS_TENANT_ACCESS_DENIED.name(),
                        0L,
                        -1L
                );
                throw new DisbursementConcurrencyException(
                        ConcurrencyConflictReason.CROSS_TENANT_ACCESS_DENIED,
                        tenantId,
                        loanId,
                        request.idempotencyKey(),
                        -1L,
                        "Cross-tenant disbursement access denied for loan " + loanId
                );
            }
            throw new IllegalArgumentException("Loan not found: " + loanId);
        }

        DisbursementAuditLedgerState loan = optionalLoan.get();
        Optional<StoredAuditIdempotency> existingIdem = store.findIdempotency(tenantId, request.idempotencyKey());
        if (existingIdem.isPresent()) {
            try {
                DisbursementAuditReceipt auditReceipt = auditTrailService.recordAndExecuteDisbursement(request);
                long fencingToken = nextFencingToken(tenantId, loanId);
                recordEvent(
                        request,
                        DisbursementConcurrencyOutcome.REPLAYED_IDEMPOTENT.name(),
                        fencingToken,
                        auditReceipt.newVersion()
                );
                return new DisbursementConcurrencyReceipt(
                        auditReceipt,
                        DisbursementConcurrencyOutcome.REPLAYED_IDEMPOTENT,
                        fencingToken,
                        0
                );
            } catch (DisbursementAuditConflictException ex) {
                recordEvent(
                        request,
                        ConcurrencyConflictReason.IDEMPOTENCY_PAYLOAD_CONFLICT.name(),
                        0L,
                        loan.version()
                );
                throw new DisbursementConcurrencyException(
                        ConcurrencyConflictReason.IDEMPOTENCY_PAYLOAD_CONFLICT,
                        tenantId,
                        loanId,
                        request.idempotencyKey(),
                        loan.version(),
                        ex.getMessage()
                );
            }
        }

        if (loan.disbursed()) {
            recordEvent(
                    request,
                    ConcurrencyConflictReason.ALREADY_DISBURSED_DIFFERENT_KEY.name(),
                    0L,
                    loan.version()
            );
            throw new DisbursementConcurrencyException(
                    ConcurrencyConflictReason.ALREADY_DISBURSED_DIFFERENT_KEY,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    loan.version(),
                    "Loan already disbursed under a different idempotency key: " + loanId
            );
        }

        if (loan.version() != request.expectedVersion()) {
            recordEvent(
                    request,
                    ConcurrencyConflictReason.STALE_OPTIMISTIC_VERSION.name(),
                    0L,
                    loan.version()
            );
            throw new DisbursementConcurrencyException(
                    ConcurrencyConflictReason.STALE_OPTIMISTIC_VERSION,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    loan.version(),
                    "Stale loan version: expected " + request.expectedVersion() + " but observed " + loan.version()
            );
        }

        try {
            DisbursementAuditReceipt auditReceipt = auditTrailService.recordAndExecuteDisbursement(request);
            long fencingToken = nextFencingToken(tenantId, loanId);
            recordEvent(
                    request,
                    DisbursementConcurrencyOutcome.EXECUTED_PRIMARY.name(),
                    fencingToken,
                    auditReceipt.newVersion()
            );
            return new DisbursementConcurrencyReceipt(
                    auditReceipt,
                    DisbursementConcurrencyOutcome.EXECUTED_PRIMARY,
                    fencingToken,
                    0
            );
        } catch (OptimisticLockingFailureException ex) {
            recordEvent(
                    request,
                    ConcurrencyConflictReason.STALE_OPTIMISTIC_VERSION.name(),
                    0L,
                    loan.version()
            );
            throw new DisbursementConcurrencyException(
                    ConcurrencyConflictReason.STALE_OPTIMISTIC_VERSION,
                    tenantId,
                    loanId,
                    request.idempotencyKey(),
                    loan.version(),
                    ex.getMessage()
            );
        }
    }

    private long nextFencingToken(UUID tenantId, UUID loanId) {
        return fencingTokensByLoan
                .computeIfAbsent(compositeKey(tenantId, loanId), ignored -> new AtomicLong(0L))
                .incrementAndGet();
    }

    private void recordEvent(
            DisbursementAuditRequest request,
            String outcomeCode,
            long fencingToken,
            long observedVersion
    ) {
        DisbursementConcurrencyEvent event = new DisbursementConcurrencyEvent(
                UUID.randomUUID(),
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                outcomeCode,
                fencingToken,
                request.expectedVersion(),
                observedVersion,
                request.actorRole(),
                request.correlationId(),
                Instant.now(clock)
        );
        List<DisbursementConcurrencyEvent> list = eventsByLoan.computeIfAbsent(
                compositeKey(request.tenantId(), request.loanId()),
                ignored -> new ArrayList<>()
        );
        synchronized (list) {
            list.add(event);
        }
    }

    private static String compositeKey(UUID tenantId, UUID loanId) {
        return tenantId + ":" + loanId;
    }
}
