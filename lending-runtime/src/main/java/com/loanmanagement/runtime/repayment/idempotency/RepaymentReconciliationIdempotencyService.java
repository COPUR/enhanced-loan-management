package com.loanmanagement.runtime.repayment.idempotency;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditReceipt;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditVerificationReport;
import com.loanmanagement.runtime.repayment.audit.RepaymentBalanceDriftException;
import com.loanmanagement.runtime.repayment.audit.RepaymentLedgerStatus;
import com.loanmanagement.runtime.repayment.audit.RepaymentReconciliationAuditTrailService;
import com.loanmanagement.runtime.repayment.audit.RepaymentScheduleInstallment;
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
import java.util.regex.Pattern;

/**
 * Single-domain BIAN loan repayment schedule reconciliation idempotency service enforcing:
 * <ul>
 *   <li>Fail-closed pre-flight schedule balance, overpayment, currency, status, tenant, and optimistic-lock checks</li>
 *   <li>Atomic IN_PROGRESS claim acquisition with stale lease reclamation</li>
 *   <li>Canonical SHA-256 payload fingerprinting rejecting conflicting key reuse fail-closed</li>
 *   <li>Zero-duplicate-mutation idempotent replay returning the immutable original repayment receipt</li>
 *   <li>Retention TTL expiry, max replay limits, explicit EXPIRED lifecycle transitions</li>
 *   <li>Tamper-evident SHA-256 hash-chained event journal and transactional outbox emission</li>
 * </ul>
 */
public class RepaymentReconciliationIdempotencyService {

    private static final int MONEY_SCALE = 2;
    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);
    private static final Pattern VALID_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9._:-]+$");

    private final RepaymentReconciliationAuditTrailService auditService;
    private final RepaymentAuditStore auditStore;
    private final RepaymentIdempotencyStore idempotencyStore;
    private final RepaymentIdempotencyPolicy policy;
    private final Clock clock;

    public RepaymentReconciliationIdempotencyService(
            RepaymentReconciliationAuditTrailService auditService,
            RepaymentAuditStore auditStore,
            RepaymentIdempotencyStore idempotencyStore,
            RepaymentIdempotencyPolicy policy,
            Clock clock
    ) {
        this.auditService = Objects.requireNonNull(auditService, "auditService must not be null");
        this.auditStore = Objects.requireNonNull(auditStore, "auditStore must not be null");
        this.idempotencyStore = Objects.requireNonNull(idempotencyStore, "idempotencyStore must not be null");
        this.policy = Objects.requireNonNull(policy, "policy must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional(rollbackFor = Exception.class)
    public RepaymentIdempotencyOutcome executeIdempotently(RepaymentAuditRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        validateIdempotencyKey(request.idempotencyKey());

        String fingerprint = computePayloadFingerprint(request);
        Instant now = Instant.now(clock);

        Optional<RepaymentIdempotencyRecord> existingOpt =
                idempotencyStore.findByKey(request.tenantId(), request.idempotencyKey());
        if (existingOpt.isPresent()) {
            return handleExistingRecord(existingOpt.get(), request, fingerprint, now);
        }

        // Fail-closed pre-flight validation BEFORE acquiring claim or creating any idempotency record
        validatePreFlightLoanAndBalance(request);

        UUID recordId = UUID.randomUUID();
        Instant expiresAt = now.plus(policy.retentionWindow());
        Instant leaseExpiresAt = now.plus(policy.inProgressLeaseTimeout());

        RepaymentIdempotencyEvent claimEvent = buildEvent(
                request.tenantId(),
                recordId,
                request.loanId(),
                1L,
                RepaymentIdempotencyEventType.CLAIM_ACQUIRED,
                request.idempotencyKey(),
                fingerprint,
                request.actorRole(),
                request.correlationId(),
                "IN_PROGRESS claim acquired",
                RepaymentIdempotencyEvent.GENESIS_HASH,
                now
        );
        RepaymentIdempotencyRecord claimRecord = new RepaymentIdempotencyRecord(
                recordId,
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                fingerprint,
                scale(request.paymentAmount()),
                request.currency(),
                RepaymentIdempotencyStatus.IN_PROGRESS,
                0,
                0L,
                1L,
                claimEvent.entryHash(),
                now,
                now,
                expiresAt,
                leaseExpiresAt,
                null
        );
        RepaymentIdempotencyOutboxEvent claimOutbox = buildOutboxEvent(claimRecord, claimEvent, now);

        boolean acquired = idempotencyStore.tryAcquireClaim(claimRecord, claimEvent, claimOutbox);
        if (!acquired) {
            RepaymentIdempotencyRecord concurrentRecord = idempotencyStore
                    .findByKey(request.tenantId(), request.idempotencyKey())
                    .orElseThrow(() -> new IllegalStateException(
                            "Concurrent idempotency claim disappeared for key: " + request.idempotencyKey()));
            return handleExistingRecord(concurrentRecord, request, fingerprint, now);
        }

        return applyRepaymentAndComplete(claimRecord, request, fingerprint, now);
    }

    @Transactional(rollbackFor = Exception.class)
    public RepaymentIdempotencyRecord expireKey(
            UUID tenantId,
            String idempotencyKey,
            String actorRole,
            String correlationId
    ) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        validateIdempotencyKey(idempotencyKey);
        if (actorRole == null || actorRole.isBlank()) {
            throw new IllegalArgumentException("actorRole must not be blank");
        }
        if (correlationId == null || correlationId.isBlank()) {
            throw new IllegalArgumentException("correlationId must not be blank");
        }

        RepaymentIdempotencyRecord existing = idempotencyStore.findByKey(tenantId, idempotencyKey)
                .orElseThrow(() -> new IllegalArgumentException("Idempotency record not found: " + idempotencyKey));
        if (existing.status() == RepaymentIdempotencyStatus.EXPIRED) {
            return existing;
        }
        if (existing.status() != RepaymentIdempotencyStatus.COMPLETED) {
            throw new IllegalStateException(
                    "Only COMPLETED idempotency records can transition to EXPIRED; current status=" + existing.status()
            );
        }

        Instant now = Instant.now(clock);
        if (now.isBefore(existing.expiresAt())) {
            throw new IllegalStateException(
                    "Idempotency key has not reached its retention expiry: " + existing.expiresAt()
            );
        }

        long nextSeq = existing.lastEventSequence() + 1L;
        long nextVersion = existing.version() + 1L;
        RepaymentIdempotencyEvent expiredEvent = buildEvent(
                tenantId,
                existing.recordId(),
                existing.loanId(),
                nextSeq,
                RepaymentIdempotencyEventType.RECORD_EXPIRED,
                idempotencyKey,
                existing.payloadFingerprint(),
                actorRole,
                correlationId,
                "Retention TTL elapsed; transitioned COMPLETED -> EXPIRED",
                existing.lastEventHash(),
                now
        );
        RepaymentIdempotencyRecord expiredRecord = new RepaymentIdempotencyRecord(
                existing.recordId(),
                existing.tenantId(),
                existing.loanId(),
                existing.idempotencyKey(),
                existing.payloadFingerprint(),
                existing.paymentAmount(),
                existing.currency(),
                RepaymentIdempotencyStatus.EXPIRED,
                existing.replayCount(),
                nextVersion,
                nextSeq,
                expiredEvent.entryHash(),
                existing.createdAt(),
                now,
                existing.expiresAt(),
                existing.leaseExpiresAt(),
                existing.completedReceipt()
        );
        RepaymentIdempotencyOutboxEvent outbox = buildOutboxEvent(expiredRecord, expiredEvent, now);
        return idempotencyStore.commitTransitionAtomically(expiredRecord, existing.version(), expiredEvent, outbox);
    }

    @Transactional(readOnly = true)
    public Optional<RepaymentIdempotencyRecord> findRecord(UUID tenantId, String idempotencyKey) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        validateIdempotencyKey(idempotencyKey);
        return idempotencyStore.findByKey(tenantId, idempotencyKey);
    }

    @Transactional(readOnly = true)
    public RepaymentIdempotencyVerificationReport verifyIdempotencyAuditAndReconcile(UUID tenantId, UUID recordId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(recordId, "recordId must not be null");

        Optional<RepaymentIdempotencyRecord> recordOpt = idempotencyStore.findById(tenantId, recordId);
        if (recordOpt.isEmpty()) {
            if (idempotencyStore.existsRecordInAnyTenant(recordId)) {
                throw new SecurityException("Cross-tenant access denied for idempotency record: " + recordId);
            }
            throw new IllegalArgumentException("Idempotency record not found: " + recordId);
        }

        RepaymentIdempotencyRecord record = recordOpt.get();
        List<RepaymentIdempotencyEvent> events = idempotencyStore.findEvents(tenantId, recordId);
        String chainFailure = verifyEventChain(record, events);
        boolean eventChainIntact = chainFailure.isEmpty();

        RepaymentAuditVerificationReport ledgerReport =
                auditService.verifyAuditTrailAndReconcile(tenantId, record.loanId());

        String combinedFailure = eventChainIntact
                ? (ledgerReport.reconciled() ? "" : ledgerReport.brokenReason())
                : chainFailure;

        return new RepaymentIdempotencyVerificationReport(
                tenantId,
                recordId,
                record.loanId(),
                eventChainIntact,
                ledgerReport.reconciled(),
                ledgerReport.scheduleBalanced(),
                ledgerReport.principalVariance(),
                ledgerReport.interestVariance(),
                events.size(),
                record.replayCount(),
                combinedFailure
        );
    }

    public static String computePayloadFingerprint(RepaymentAuditRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        String canonical = String.join(
                "|",
                request.tenantId().toString(),
                request.loanId().toString(),
                scale(request.paymentAmount()).toPlainString(),
                request.currency(),
                request.actorRole()
        );
        return sha256Hex(canonical);
    }

    private RepaymentIdempotencyOutcome handleExistingRecord(
            RepaymentIdempotencyRecord existing,
            RepaymentAuditRequest request,
            String fingerprint,
            Instant now
    ) {
        if (!existing.payloadFingerprint().equals(fingerprint)) {
            appendRejectionAudit(
                    existing,
                    RepaymentIdempotencyEventType.CONFLICT_REJECTED,
                    fingerprint,
                    request.actorRole(),
                    request.correlationId(),
                    "Conflicting payload fingerprint for idempotency key",
                    now
            );
            throw new RepaymentIdempotencyConflictException(
                    "Idempotency key reused with conflicting payload: " + request.idempotencyKey()
            );
        }

        if (existing.status() == RepaymentIdempotencyStatus.COMPLETED) {
            if (!now.isBefore(existing.expiresAt())) {
                throw new RepaymentIdempotencyExpiredException(
                        "IDEMPOTENCY_KEY_EXPIRED",
                        "Idempotency key retention window expired at " + existing.expiresAt()
                );
            }
            if (existing.replayCount() >= policy.maxReplayCount()) {
                throw new RepaymentIdempotencyExpiredException(
                        "MAX_REPLAY_LIMIT_EXCEEDED",
                        "Idempotency key exceeded maximum replay count of " + policy.maxReplayCount()
                );
            }
            return recordIdempotentReplay(existing, request, fingerprint, now);
        }

        if (existing.status() == RepaymentIdempotencyStatus.EXPIRED) {
            throw new RepaymentIdempotencyExpiredException(
                    "IDEMPOTENCY_KEY_EXPIRED",
                    "Idempotency key is already EXPIRED: " + request.idempotencyKey()
            );
        }

        if (existing.status() == RepaymentIdempotencyStatus.REJECTED) {
            throw new RepaymentIdempotencyConflictException(
                    "Idempotency key was previously rejected: " + request.idempotencyKey()
            );
        }

        // Status is IN_PROGRESS
        if (now.isBefore(existing.leaseExpiresAt())) {
            appendRejectionAudit(
                    existing,
                    RepaymentIdempotencyEventType.IN_PROGRESS_REJECTED,
                    fingerprint,
                    request.actorRole(),
                    request.correlationId(),
                    "Active IN_PROGRESS lease held until " + existing.leaseExpiresAt(),
                    now
            );
            throw new RepaymentIdempotencyInProgressException(
                    "Repayment request is already in progress for idempotency key: " + request.idempotencyKey()
            );
        }

        // Stale lease expired: validate pre-flight before reclaiming and applying repayment
        validatePreFlightLoanAndBalance(request);
        RepaymentIdempotencyRecord reclaimed = reclaimStaleLease(existing, request, fingerprint, now);
        return applyRepaymentAndComplete(reclaimed, request, fingerprint, now);
    }

    private RepaymentIdempotencyOutcome recordIdempotentReplay(
            RepaymentIdempotencyRecord existing,
            RepaymentAuditRequest request,
            String fingerprint,
            Instant now
    ) {
        long nextSeq = existing.lastEventSequence() + 1L;
        long nextVersion = existing.version() + 1L;
        int nextReplayCount = existing.replayCount() + 1;

        RepaymentIdempotencyEvent replayEvent = buildEvent(
                existing.tenantId(),
                existing.recordId(),
                existing.loanId(),
                nextSeq,
                RepaymentIdempotencyEventType.IDEMPOTENT_REPLAY,
                existing.idempotencyKey(),
                fingerprint,
                request.actorRole(),
                request.correlationId(),
                "Idempotent replay #" + nextReplayCount + " served from cached receipt with zero ledger mutation",
                existing.lastEventHash(),
                now
        );
        RepaymentIdempotencyRecord updated = new RepaymentIdempotencyRecord(
                existing.recordId(),
                existing.tenantId(),
                existing.loanId(),
                existing.idempotencyKey(),
                existing.payloadFingerprint(),
                existing.paymentAmount(),
                existing.currency(),
                RepaymentIdempotencyStatus.COMPLETED,
                nextReplayCount,
                nextVersion,
                nextSeq,
                replayEvent.entryHash(),
                existing.createdAt(),
                now,
                existing.expiresAt(),
                existing.leaseExpiresAt(),
                existing.completedReceipt()
        );
        RepaymentIdempotencyOutboxEvent outbox = buildOutboxEvent(updated, replayEvent, now);
        idempotencyStore.commitTransitionAtomically(updated, existing.version(), replayEvent, outbox);

        return new RepaymentIdempotencyOutcome(
                updated.recordId(),
                updated.tenantId(),
                updated.loanId(),
                updated.idempotencyKey(),
                updated.status(),
                true,
                nextReplayCount,
                fingerprint,
                existing.completedReceipt(),
                replayEvent,
                outbox
        );
    }

    private RepaymentIdempotencyRecord reclaimStaleLease(
            RepaymentIdempotencyRecord stale,
            RepaymentAuditRequest request,
            String fingerprint,
            Instant now
    ) {
        long nextSeq = stale.lastEventSequence() + 1L;
        long nextVersion = stale.version() + 1L;
        Instant renewedLease = now.plus(policy.inProgressLeaseTimeout());

        RepaymentIdempotencyEvent reclaimEvent = buildEvent(
                stale.tenantId(),
                stale.recordId(),
                stale.loanId(),
                nextSeq,
                RepaymentIdempotencyEventType.LEASE_RECLAIMED,
                stale.idempotencyKey(),
                fingerprint,
                request.actorRole(),
                request.correlationId(),
                "Reclaimed expired IN_PROGRESS lease",
                stale.lastEventHash(),
                now
        );
        RepaymentIdempotencyRecord reclaimed = new RepaymentIdempotencyRecord(
                stale.recordId(),
                stale.tenantId(),
                stale.loanId(),
                stale.idempotencyKey(),
                stale.payloadFingerprint(),
                stale.paymentAmount(),
                stale.currency(),
                RepaymentIdempotencyStatus.IN_PROGRESS,
                stale.replayCount(),
                nextVersion,
                nextSeq,
                reclaimEvent.entryHash(),
                stale.createdAt(),
                now,
                stale.expiresAt(),
                renewedLease,
                null
        );
        RepaymentIdempotencyOutboxEvent outbox = buildOutboxEvent(reclaimed, reclaimEvent, now);
        return idempotencyStore.commitTransitionAtomically(reclaimed, stale.version(), reclaimEvent, outbox);
    }

    private RepaymentIdempotencyOutcome applyRepaymentAndComplete(
            RepaymentIdempotencyRecord activeClaim,
            RepaymentAuditRequest request,
            String fingerprint,
            Instant now
    ) {
        RepaymentAuditReceipt receipt = auditService.recordAndApplyRepayment(request);
        RepaymentAuditVerificationReport postCheck =
                auditService.verifyAuditTrailAndReconcile(request.tenantId(), request.loanId());
        if (!postCheck.reconciled() || !postCheck.scheduleBalanced()) {
            throw new RepaymentBalanceDriftException(
                    "POST_REPAYMENT_BALANCE_DRIFT",
                    "Post-repayment reconciliation failed: " + postCheck.brokenReason()
            );
        }

        long nextSeq = activeClaim.lastEventSequence() + 1L;
        long nextVersion = activeClaim.version() + 1L;
        RepaymentIdempotencyEvent committedEvent = buildEvent(
                activeClaim.tenantId(),
                activeClaim.recordId(),
                activeClaim.loanId(),
                nextSeq,
                RepaymentIdempotencyEventType.REPAYMENT_COMMITTED,
                activeClaim.idempotencyKey(),
                fingerprint,
                request.actorRole(),
                request.correlationId(),
                "Repayment applied and reconciled with 0.00 principal/interest variance",
                activeClaim.lastEventHash(),
                now
        );
        RepaymentIdempotencyRecord completed = new RepaymentIdempotencyRecord(
                activeClaim.recordId(),
                activeClaim.tenantId(),
                activeClaim.loanId(),
                activeClaim.idempotencyKey(),
                activeClaim.payloadFingerprint(),
                activeClaim.paymentAmount(),
                activeClaim.currency(),
                RepaymentIdempotencyStatus.COMPLETED,
                activeClaim.replayCount(),
                nextVersion,
                nextSeq,
                committedEvent.entryHash(),
                activeClaim.createdAt(),
                now,
                activeClaim.expiresAt(),
                activeClaim.leaseExpiresAt(),
                receipt
        );
        RepaymentIdempotencyOutboxEvent outbox = buildOutboxEvent(completed, committedEvent, now);
        idempotencyStore.commitTransitionAtomically(completed, activeClaim.version(), committedEvent, outbox);

        return new RepaymentIdempotencyOutcome(
                completed.recordId(),
                completed.tenantId(),
                completed.loanId(),
                completed.idempotencyKey(),
                completed.status(),
                false,
                completed.replayCount(),
                fingerprint,
                receipt,
                committedEvent,
                outbox
        );
    }

    private void appendRejectionAudit(
            RepaymentIdempotencyRecord existing,
            RepaymentIdempotencyEventType eventType,
            String attemptedFingerprint,
            String actorRole,
            String correlationId,
            String detail,
            Instant now
    ) {
        long nextSeq = existing.lastEventSequence() + 1L;
        long nextVersion = existing.version() + 1L;
        RepaymentIdempotencyEvent rejectionEvent = buildEvent(
                existing.tenantId(),
                existing.recordId(),
                existing.loanId(),
                nextSeq,
                eventType,
                existing.idempotencyKey(),
                attemptedFingerprint,
                actorRole,
                correlationId,
                detail,
                existing.lastEventHash(),
                now
        );
        RepaymentIdempotencyRecord updated = new RepaymentIdempotencyRecord(
                existing.recordId(),
                existing.tenantId(),
                existing.loanId(),
                existing.idempotencyKey(),
                existing.payloadFingerprint(),
                existing.paymentAmount(),
                existing.currency(),
                existing.status(),
                existing.replayCount(),
                nextVersion,
                nextSeq,
                rejectionEvent.entryHash(),
                existing.createdAt(),
                now,
                existing.expiresAt(),
                existing.leaseExpiresAt(),
                existing.completedReceipt()
        );
        idempotencyStore.recordRejectedAuditEvent(updated, existing.version(), rejectionEvent);
    }

    private void validatePreFlightLoanAndBalance(RepaymentAuditRequest request) {
        Optional<RepaymentAuditLedgerState> loanOpt = auditStore.findLoan(request.tenantId(), request.loanId());
        if (loanOpt.isEmpty()) {
            if (auditStore.existsLoanInAnyTenant(request.loanId())) {
                throw new SecurityException("Cross-tenant access denied for loan: " + request.loanId());
            }
            throw new IllegalArgumentException("Loan not found: " + request.loanId());
        }

        RepaymentAuditLedgerState loan = loanOpt.get();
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
        if (loan.version() != request.expectedVersion()) {
            throw new OptimisticLockingFailureException(
                    "Stale loan version: expected " + request.expectedVersion() + " but was " + loan.version()
            );
        }

        Optional<String> driftReason = checkScheduleBalanceInvariants(loan);
        if (driftReason.isPresent()) {
            throw new RepaymentBalanceDriftException("PRE_REPAYMENT_BALANCE_DRIFT", driftReason.get());
        }

        BigDecimal payment = scale(request.paymentAmount());
        BigDecimal payoffRemaining = loan.totalPayoffRemaining();
        if (payment.compareTo(payoffRemaining) > 0) {
            throw new RepaymentBalanceDriftException(
                    "OVERPAYMENT_EXCEEDS_PAYOFF",
                    "Payment " + payment + " exceeds remaining payoff " + payoffRemaining
            );
        }
    }

    private static Optional<String> checkScheduleBalanceInvariants(RepaymentAuditLedgerState loan) {
        if (loan.remainingPrincipal().signum() < 0) {
            return Optional.of("Negative remaining principal: " + loan.remainingPrincipal());
        }
        BigDecimal principalSum = scale(loan.remainingPrincipal().add(loan.totalPrincipalPaid()));
        if (principalSum.compareTo(loan.originalPrincipal()) != 0) {
            return Optional.of("Principal conservation drift: remaining " + loan.remainingPrincipal()
                    + " + paid " + loan.totalPrincipalPaid() + " != original " + loan.originalPrincipal());
        }
        BigDecimal scheduleRemainingPrincipal = loan.installments().stream()
                .map(RepaymentScheduleInstallment::remainingPrincipal)
                .reduce(ZERO, BigDecimal::add);
        if (scale(scheduleRemainingPrincipal).compareTo(loan.remainingPrincipal()) != 0) {
            return Optional.of("Schedule remaining principal " + scale(scheduleRemainingPrincipal)
                    + " does not match ledger remaining principal " + loan.remainingPrincipal());
        }
        BigDecimal scheduleTotalInterest = loan.installments().stream()
                .map(RepaymentScheduleInstallment::scheduledInterest)
                .reduce(ZERO, BigDecimal::add);
        if (scale(scheduleTotalInterest).compareTo(loan.totalInterestAccrued()) != 0) {
            return Optional.of("Schedule interest " + scale(scheduleTotalInterest)
                    + " does not match accrued interest " + loan.totalInterestAccrued());
        }
        return Optional.empty();
    }

    private static String verifyEventChain(
            RepaymentIdempotencyRecord record,
            List<RepaymentIdempotencyEvent> events
    ) {
        if (events.isEmpty()) {
            return "Idempotency event journal is empty";
        }
        String expectedPrev = RepaymentIdempotencyEvent.GENESIS_HASH;
        long expectedSeq = 1L;
        for (RepaymentIdempotencyEvent event : events) {
            if (event.eventSequence() != expectedSeq) {
                return "Sequence gap: expected " + expectedSeq + " but found " + event.eventSequence();
            }
            if (!expectedPrev.equals(event.previousHash())) {
                return "Previous hash mismatch at sequence " + expectedSeq;
            }
            String recomputed = RepaymentIdempotencyEvent.computeEntryHash(
                    event.tenantId(),
                    event.recordId(),
                    event.loanId(),
                    event.eventSequence(),
                    event.eventType(),
                    event.idempotencyKey(),
                    event.payloadFingerprint(),
                    event.actorRole(),
                    event.correlationId(),
                    event.detail(),
                    event.previousHash(),
                    event.recordedAt()
            );
            if (!recomputed.equals(event.entryHash())) {
                return "Hash mismatch at sequence " + expectedSeq;
            }
            expectedPrev = event.entryHash();
            expectedSeq++;
        }
        if (events.size() != record.lastEventSequence()) {
            return "Event count " + events.size() + " does not match record sequence " + record.lastEventSequence();
        }
        if (!expectedPrev.equals(record.lastEventHash())) {
            return "Record head hash does not match latest event hash";
        }
        return "";
    }

    private void validateIdempotencyKey(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey must not be blank");
        }
        if (key.length() > policy.maxIdempotencyKeyLength()) {
            throw new IllegalArgumentException(
                    "idempotencyKey length " + key.length() + " exceeds max " + policy.maxIdempotencyKeyLength()
            );
        }
        if (!VALID_KEY_PATTERN.matcher(key).matches()) {
            throw new IllegalArgumentException("idempotencyKey contains invalid characters: " + key);
        }
    }

    private static RepaymentIdempotencyEvent buildEvent(
            UUID tenantId,
            UUID recordId,
            UUID loanId,
            long sequence,
            RepaymentIdempotencyEventType eventType,
            String idempotencyKey,
            String payloadFingerprint,
            String actorRole,
            String correlationId,
            String detail,
            String previousHash,
            Instant recordedAt
    ) {
        String entryHash = RepaymentIdempotencyEvent.computeEntryHash(
                tenantId,
                recordId,
                loanId,
                sequence,
                eventType,
                idempotencyKey,
                payloadFingerprint,
                actorRole,
                correlationId,
                detail,
                previousHash,
                recordedAt
        );
        return new RepaymentIdempotencyEvent(
                UUID.randomUUID(),
                tenantId,
                recordId,
                loanId,
                sequence,
                eventType,
                idempotencyKey,
                payloadFingerprint,
                actorRole,
                correlationId,
                detail,
                previousHash,
                entryHash,
                recordedAt
        );
    }

    private static RepaymentIdempotencyOutboxEvent buildOutboxEvent(
            RepaymentIdempotencyRecord record,
            RepaymentIdempotencyEvent event,
            Instant now
    ) {
        String payloadJson = String.format(
                "{\"recordId\":\"%s\",\"eventId\":\"%s\",\"tenantId\":\"%s\",\"loanId\":\"%s\",\"idempotencyKey\":\"%s\",\"status\":\"%s\",\"eventType\":\"%s\",\"eventSequence\":%d,\"replayCount\":%d,\"paymentAmount\":\"%s\",\"currency\":\"%s\",\"entryHash\":\"%s\",\"version\":%d}",
                record.recordId(),
                event.eventId(),
                record.tenantId(),
                record.loanId(),
                record.idempotencyKey(),
                record.status().name(),
                event.eventType().name(),
                event.eventSequence(),
                record.replayCount(),
                scale(record.paymentAmount()).toPlainString(),
                record.currency(),
                event.entryHash(),
                record.version()
        );
        return new RepaymentIdempotencyOutboxEvent(
                UUID.randomUUID(),
                record.tenantId(),
                record.recordId(),
                record.loanId(),
                RepaymentIdempotencyOutboxEvent.EVENT_TYPE,
                payloadJson,
                now
        );
    }

    private static BigDecimal scale(BigDecimal value) {
        return value.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }
}
