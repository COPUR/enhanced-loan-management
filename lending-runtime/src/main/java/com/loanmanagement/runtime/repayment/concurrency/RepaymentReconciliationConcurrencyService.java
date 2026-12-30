package com.loanmanagement.runtime.repayment.concurrency;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditConflictException;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditReceipt;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditVerificationReport;
import com.loanmanagement.runtime.repayment.audit.RepaymentBalanceDriftException;
import com.loanmanagement.runtime.repayment.audit.RepaymentReconciliationAuditTrailService;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Single-domain BIAN loan repayment schedule reconciliation concurrency service enforcing:
 * - Per-(tenantId, loanId) fair lock serialization with bounded timeout
 * - Single-flight idempotency deduplication with payload fingerprint verification
 * - Optimistic fail-fast or bounded serialized-retry version CAS
 * - Fail-closed overpayment and negative balance drift protection under concurrent races
 * - Tamper-evident SHA-256 hash-chained concurrency audit log and atomic transactional outbox
 */
public class RepaymentReconciliationConcurrencyService {

    private static final int MONEY_SCALE = 2;

    private final RepaymentReconciliationAuditTrailService auditService;
    private final RepaymentAuditStore auditStore;
    private final RepaymentConcurrencyStore concurrencyStore;
    private final RepaymentConcurrencyPolicy policy;
    private final Clock clock;
    private final ConcurrentHashMap<String, ReentrantLock> loanLocks = new ConcurrentHashMap<>();

    public RepaymentReconciliationConcurrencyService(
            RepaymentReconciliationAuditTrailService auditService,
            RepaymentAuditStore auditStore,
            RepaymentConcurrencyStore concurrencyStore,
            RepaymentConcurrencyPolicy policy,
            Clock clock
    ) {
        this.auditService = Objects.requireNonNull(auditService, "auditService must not be null");
        this.auditStore = Objects.requireNonNull(auditStore, "auditStore must not be null");
        this.concurrencyStore = Objects.requireNonNull(concurrencyStore, "concurrencyStore must not be null");
        this.policy = Objects.requireNonNull(policy, "policy must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional(rollbackFor = Exception.class)
    public RepaymentConcurrencyOutcome executeConcurrently(RepaymentAuditRequest request) {
        Objects.requireNonNull(request, "request must not be null");

        String lockKey = request.tenantId() + ":" + request.loanId();
        ReentrantLock lock = loanLocks.computeIfAbsent(lockKey, ignored -> new ReentrantLock(true));
        boolean acquired;
        try {
            acquired = lock.tryLock(policy.lockTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new RepaymentConcurrencyLockTimeoutException(
                    "Interrupted while waiting for repayment concurrency lock on loan " + request.loanId(), ex
            );
        }

        if (!acquired) {
            recordStandaloneEventIfLoanAccessible(
                    request.tenantId(),
                    request.loanId(),
                    RepaymentConcurrencyEventType.LOCK_TIMEOUT,
                    request.idempotencyKey(),
                    request.expectedVersion(),
                    0,
                    "lock_timeout_ms=" + policy.lockTimeout().toMillis()
            );
            throw new RepaymentConcurrencyLockTimeoutException(
                    "Timed out acquiring repayment concurrency lock for loan " + request.loanId()
            );
        }

        try {
            return executeUnderLoanLock(request);
        } finally {
            lock.unlock();
        }
    }

    private RepaymentConcurrencyOutcome executeUnderLoanLock(RepaymentAuditRequest request) {
        RepaymentAuditLedgerState currentLoan = loadTenantLoanOrFail(request.tenantId(), request.loanId());
        String fingerprint = payloadFingerprint(request);

        Optional<RepaymentConcurrencyRecord> existingOpt =
                concurrencyStore.findRecordByIdempotencyKey(request.tenantId(), request.idempotencyKey());
        if (existingOpt.isPresent()) {
            RepaymentConcurrencyRecord existing = existingOpt.get();
            if (!existing.payloadFingerprint().equals(fingerprint)) {
                appendRejectionEvent(
                        request.tenantId(),
                        request.loanId(),
                        RepaymentConcurrencyEventType.IDEMPOTENCY_CONFLICT,
                        request.idempotencyKey(),
                        currentLoan.version(),
                        0,
                        "payload_fingerprint_mismatch"
                );
                throw new RepaymentAuditConflictException(
                        "Idempotency key reused with conflicting payload: " + request.idempotencyKey()
                );
            }

            RepaymentAuditReceipt replayReceipt = auditService.recordAndApplyRepayment(request);
            Instant now = Instant.now(clock);
            RepaymentConcurrencyEvent replayEvent = buildChainedEvent(
                    request.tenantId(),
                    request.loanId(),
                    RepaymentConcurrencyEventType.REPLAYED,
                    request.idempotencyKey(),
                    replayReceipt.newVersion(),
                    0,
                    "replayed_repayment_id=" + replayReceipt.repaymentId(),
                    now
            );
            RepaymentConcurrencyOutboxEvent outbox = buildOutboxEvent(
                    existing.concurrencyId(),
                    request.tenantId(),
                    request.loanId(),
                    RepaymentConcurrencyStatus.REPLAYED,
                    replayReceipt,
                    replayEvent,
                    now
            );
            concurrencyStore.commitConcurrencyTransitionAtomically(null, replayEvent, outbox);
            return new RepaymentConcurrencyOutcome(
                    existing.concurrencyId(),
                    request.tenantId(),
                    request.loanId(),
                    request.idempotencyKey(),
                    RepaymentConcurrencyStatus.REPLAYED,
                    true,
                    0,
                    replayReceipt,
                    replayEvent,
                    outbox
            );
        }

        int maxRetries = policy.mode() == ConcurrencyMode.SERIALIZED_RETRY ? policy.maxVersionRetries() : 0;
        RepaymentAuditRequest candidateRequest = request;
        int retriesUsed = 0;

        while (true) {
            try {
                RepaymentAuditReceipt receipt = auditService.recordAndApplyRepayment(candidateRequest);
                Instant now = Instant.now(clock);
                UUID concurrencyId = UUID.randomUUID();
                RepaymentConcurrencyRecord record = new RepaymentConcurrencyRecord(
                        concurrencyId,
                        request.tenantId(),
                        request.loanId(),
                        request.idempotencyKey(),
                        fingerprint,
                        RepaymentConcurrencyStatus.COMMITTED,
                        retriesUsed,
                        receipt,
                        now
                );
                RepaymentConcurrencyEvent committedEvent = buildChainedEvent(
                        request.tenantId(),
                        request.loanId(),
                        RepaymentConcurrencyEventType.COMMITTED,
                        request.idempotencyKey(),
                        receipt.newVersion(),
                        retriesUsed,
                        "committed_repayment_id=" + receipt.repaymentId(),
                        now
                );
                RepaymentConcurrencyOutboxEvent outbox = buildOutboxEvent(
                        concurrencyId,
                        request.tenantId(),
                        request.loanId(),
                        RepaymentConcurrencyStatus.COMMITTED,
                        receipt,
                        committedEvent,
                        now
                );
                concurrencyStore.commitConcurrencyTransitionAtomically(record, committedEvent, outbox);
                return new RepaymentConcurrencyOutcome(
                        concurrencyId,
                        request.tenantId(),
                        request.loanId(),
                        request.idempotencyKey(),
                        RepaymentConcurrencyStatus.COMMITTED,
                        false,
                        retriesUsed,
                        receipt,
                        committedEvent,
                        outbox
                );
            } catch (OptimisticLockingFailureException optEx) {
                RepaymentAuditLedgerState refreshed = loadTenantLoanOrFail(request.tenantId(), request.loanId());
                if (retriesUsed >= maxRetries) {
                    appendRejectionEvent(
                            request.tenantId(),
                            request.loanId(),
                            RepaymentConcurrencyEventType.VERSION_CONFLICT,
                            request.idempotencyKey(),
                            refreshed.version(),
                            retriesUsed,
                            "expected=" + candidateRequest.expectedVersion() + ",actual=" + refreshed.version()
                    );
                    throw optEx;
                }
                retriesUsed++;
                candidateRequest = new RepaymentAuditRequest(
                        request.tenantId(),
                        request.loanId(),
                        request.idempotencyKey(),
                        request.paymentAmount(),
                        request.currency(),
                        request.actorRole(),
                        request.correlationId(),
                        refreshed.version()
                );
            } catch (RepaymentBalanceDriftException driftEx) {
                RepaymentAuditLedgerState refreshed = loadTenantLoanOrFail(request.tenantId(), request.loanId());
                appendRejectionEvent(
                        request.tenantId(),
                        request.loanId(),
                        RepaymentConcurrencyEventType.OVERPAYMENT_REJECTED,
                        request.idempotencyKey(),
                        refreshed.version(),
                        retriesUsed,
                        driftEx.errorCode()
                );
                throw driftEx;
            } catch (RepaymentAuditConflictException conflictEx) {
                RepaymentAuditLedgerState refreshed = loadTenantLoanOrFail(request.tenantId(), request.loanId());
                appendRejectionEvent(
                        request.tenantId(),
                        request.loanId(),
                        RepaymentConcurrencyEventType.IDEMPOTENCY_CONFLICT,
                        request.idempotencyKey(),
                        refreshed.version(),
                        retriesUsed,
                        "idempotency_conflict"
                );
                throw conflictEx;
            }
        }
    }

    @Transactional(readOnly = true)
    public RepaymentConcurrencyVerificationReport verifyConcurrencyIntegrity(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");

        RepaymentAuditVerificationReport ledgerReport = auditService.verifyAuditTrailAndReconcile(tenantId, loanId);
        List<RepaymentConcurrencyEvent> events = concurrencyStore.findEvents(tenantId, loanId);

        boolean chainIntact = true;
        String brokenReason = "";
        String expectedPrevHash = RepaymentConcurrencyEvent.GENESIS_HASH;
        long expectedSeq = 1L;
        int committedCount = 0;
        int replayedCount = 0;
        int conflictCount = 0;

        for (RepaymentConcurrencyEvent event : events) {
            if (event.sequenceNumber() != expectedSeq) {
                chainIntact = false;
                brokenReason = "sequence gap at expected=" + expectedSeq + " actual=" + event.sequenceNumber();
                break;
            }
            if (!expectedPrevHash.equals(event.previousHash())) {
                chainIntact = false;
                brokenReason = "previousHash mismatch at seq=" + expectedSeq;
                break;
            }
            String recomputed = RepaymentConcurrencyEvent.computeEntryHash(
                    event.tenantId(),
                    event.loanId(),
                    event.sequenceNumber(),
                    event.eventType(),
                    event.idempotencyKey(),
                    event.observedVersion(),
                    event.versionRetriesUsed(),
                    event.detail(),
                    event.previousHash(),
                    event.recordedAt()
            );
            if (!recomputed.equals(event.entryHash())) {
                chainIntact = false;
                brokenReason = "entryHash tampered at seq=" + expectedSeq;
                break;
            }
            if (event.eventType() == RepaymentConcurrencyEventType.COMMITTED) {
                committedCount++;
            } else if (event.eventType() == RepaymentConcurrencyEventType.REPLAYED) {
                replayedCount++;
            } else {
                conflictCount++;
            }
            expectedPrevHash = event.entryHash();
            expectedSeq++;
        }

        boolean ledgerReconciled = ledgerReport.chainIntact()
                && ledgerReport.scheduleBalanced()
                && ledgerReport.reconciled();

        return new RepaymentConcurrencyVerificationReport(
                tenantId,
                loanId,
                chainIntact,
                ledgerReconciled,
                events.size(),
                committedCount,
                replayedCount,
                conflictCount,
                brokenReason
        );
    }

    private RepaymentAuditLedgerState loadTenantLoanOrFail(UUID tenantId, UUID loanId) {
        Optional<RepaymentAuditLedgerState> found = auditStore.findLoan(tenantId, loanId);
        if (found.isPresent()) {
            return found.get();
        }
        if (auditStore.existsLoanInAnyTenant(loanId)) {
            throw new SecurityException("Cross-tenant loan access denied");
        }
        throw new IllegalArgumentException("Loan not found in tenant scope: " + loanId);
    }

    private void recordStandaloneEventIfLoanAccessible(
            UUID tenantId,
            UUID loanId,
            RepaymentConcurrencyEventType eventType,
            String idempotencyKey,
            long observedVersion,
            int retriesUsed,
            String detail
    ) {
        if (auditStore.findLoan(tenantId, loanId).isPresent()) {
            appendRejectionEvent(tenantId, loanId, eventType, idempotencyKey, observedVersion, retriesUsed, detail);
        }
    }

    private void appendRejectionEvent(
            UUID tenantId,
            UUID loanId,
            RepaymentConcurrencyEventType eventType,
            String idempotencyKey,
            long observedVersion,
            int retriesUsed,
            String detail
    ) {
        Instant now = Instant.now(clock);
        RepaymentConcurrencyEvent event = buildChainedEvent(
                tenantId, loanId, eventType, idempotencyKey, observedVersion, retriesUsed, detail, now
        );
        concurrencyStore.commitConcurrencyTransitionAtomically(null, event, null);
    }

    private RepaymentConcurrencyEvent buildChainedEvent(
            UUID tenantId,
            UUID loanId,
            RepaymentConcurrencyEventType eventType,
            String idempotencyKey,
            long observedVersion,
            int retriesUsed,
            String detail,
            Instant now
    ) {
        List<RepaymentConcurrencyEvent> existing = concurrencyStore.findEvents(tenantId, loanId);
        long nextSeq = existing.size() + 1L;
        String prevHash = existing.isEmpty()
                ? RepaymentConcurrencyEvent.GENESIS_HASH
                : existing.get(existing.size() - 1).entryHash();
        String entryHash = RepaymentConcurrencyEvent.computeEntryHash(
                tenantId,
                loanId,
                nextSeq,
                eventType,
                idempotencyKey,
                observedVersion,
                retriesUsed,
                detail,
                prevHash,
                now
        );
        return new RepaymentConcurrencyEvent(
                UUID.randomUUID(),
                tenantId,
                loanId,
                nextSeq,
                eventType,
                idempotencyKey,
                observedVersion,
                retriesUsed,
                detail,
                prevHash,
                entryHash,
                now
        );
    }

    private static RepaymentConcurrencyOutboxEvent buildOutboxEvent(
            UUID concurrencyId,
            UUID tenantId,
            UUID loanId,
            RepaymentConcurrencyStatus status,
            RepaymentAuditReceipt receipt,
            RepaymentConcurrencyEvent event,
            Instant now
    ) {
        String payload = "{"
                + "\"concurrencyId\":\"" + concurrencyId + "\","
                + "\"tenantId\":\"" + tenantId + "\","
                + "\"loanId\":\"" + loanId + "\","
                + "\"repaymentId\":\"" + receipt.repaymentId() + "\","
                + "\"status\":\"" + status.name() + "\","
                + "\"sequenceNumber\":" + event.sequenceNumber() + ","
                + "\"ledgerVersion\":" + receipt.newVersion() + ","
                + "\"entryHash\":\"" + event.entryHash() + "\""
                + "}";
        return new RepaymentConcurrencyOutboxEvent(
                UUID.randomUUID(),
                tenantId,
                concurrencyId,
                loanId,
                RepaymentConcurrencyOutboxEvent.EVENT_TYPE,
                payload,
                now
        );
    }

    private static String payloadFingerprint(RepaymentAuditRequest request) {
        BigDecimal normalized = request.paymentAmount().setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);
        String canonical = request.tenantId() + "|" + request.loanId() + "|" + normalized.toPlainString()
                + "|" + request.currency();
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashed);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
