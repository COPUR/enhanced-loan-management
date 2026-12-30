package com.loanmanagement.runtime.disbursement.recovery;

import com.loanmanagement.runtime.disbursement.audit.AuditChainVerificationReport;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditConflictException;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditLedgerState;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditReceipt;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditRequest;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditStore;
import com.loanmanagement.runtime.disbursement.audit.DisbursementAuditTrailService;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Single-domain BIAN loan disbursement recovery and ledger reconciliation service.
 * Enforces fail-closed pre-flight tenant, amount, currency, version, and double-disbursement
 * guards before any outbound settlement call; bounded retries with deterministic exponential
 * backoff; per-tenant circuit breaking (CLOSED -> OPEN -> HALF_OPEN -> CLOSED); dead-letter
 * quarantine with idempotent replay and compensation; SHA-256 hash-chained append-only attempt
 * trails; and atomic single-domain ledger + reconciliation + transactional outbox commits.
 */
public class DisbursementReconciliationRecoveryService {

    private static final int MONEY_SCALE = 2;

    private final DisbursementAuditTrailService auditService;
    private final DisbursementAuditStore auditStore;
    private final DisbursementRecoveryStore recoveryStore;
    private final DisbursementDownstreamGateway downstreamGateway;
    private final DisbursementRecoveryPolicy policy;
    private final Clock clock;
    private final Map<UUID, TenantCircuitBreaker> breakersByTenant = new ConcurrentHashMap<>();

    public DisbursementReconciliationRecoveryService(
            DisbursementAuditTrailService auditService,
            DisbursementAuditStore auditStore,
            DisbursementRecoveryStore recoveryStore,
            DisbursementDownstreamGateway downstreamGateway,
            DisbursementRecoveryPolicy policy,
            Clock clock
    ) {
        this.auditService = Objects.requireNonNull(auditService, "auditService must not be null");
        this.auditStore = Objects.requireNonNull(auditStore, "auditStore must not be null");
        this.recoveryStore = Objects.requireNonNull(recoveryStore, "recoveryStore must not be null");
        this.downstreamGateway = Objects.requireNonNull(downstreamGateway, "downstreamGateway must not be null");
        this.policy = Objects.requireNonNull(policy, "policy must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public DisbursementRecoveryOutcome executeWithRecovery(DisbursementAuditRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        String fingerprint = payloadFingerprint(request);

        Optional<DisbursementRecoveryRecord> existingOpt =
                recoveryStore.findByIdempotencyKey(request.tenantId(), request.idempotencyKey());
        if (existingOpt.isPresent()) {
            DisbursementRecoveryRecord existing = existingOpt.get();
            if (!existing.payloadFingerprint().equals(fingerprint)) {
                throw new DisbursementAuditConflictException(
                        "Idempotency key reused with conflicting payload: " + request.idempotencyKey()
                );
            }
            return toReplayedOutcome(existing);
        }

        // Pre-flight fail-closed domain, tenant, principal, currency, version, and double-payout guards
        // execute strictly before any outbound settlement synchronization call.
        validatePreFlightBeforeDownstream(request);

        UUID recoveryId = UUID.randomUUID();
        TenantCircuitBreaker breaker = breakerFor(request.tenantId());
        DisbursementCircuitBreakerState initialState = breaker.evaluateState(Instant.now(clock));

        if (initialState == DisbursementCircuitBreakerState.OPEN) {
            Instant now = Instant.now(clock);
            DisbursementRecoveryAttempt attempt = buildAttempt(
                    request.tenantId(),
                    recoveryId,
                    request.loanId(),
                    1,
                    DisbursementRecoveryAttemptOutcome.CIRCUIT_OPEN_REJECTED,
                    "CIRCUIT_BREAKER_OPEN",
                    0L,
                    DisbursementRecoveryAttempt.GENESIS_HASH,
                    now
            );
            return persistDeadLetter(
                    recoveryId,
                    request,
                    fingerprint,
                    List.of(attempt),
                    "CIRCUIT_BREAKER_OPEN",
                    "Downstream circuit breaker is OPEN; request quarantined without calling downstream",
                    now
            );
        }

        List<DisbursementRecoveryAttempt> attempts = new ArrayList<>();
        String prevHash = DisbursementRecoveryAttempt.GENESIS_HASH;
        String lastErrorCode = "";
        String lastFailureReason = "";
        String downstreamRef = null;

        for (int attemptNum = 1; attemptNum <= policy.maxAttempts(); attemptNum++) {
            Instant attemptTime = Instant.now(clock);
            try {
                downstreamRef = downstreamGateway.notifyAndSyncDisbursement(request, attemptNum);
                breaker.recordSuccess();
                DisbursementRecoveryAttempt succeededAttempt = buildAttempt(
                        request.tenantId(),
                        recoveryId,
                        request.loanId(),
                        attemptNum,
                        DisbursementRecoveryAttemptOutcome.SUCCEEDED,
                        "",
                        0L,
                        prevHash,
                        attemptTime
                );
                attempts.add(succeededAttempt);
                break;
            } catch (DisbursementTransientDownstreamException ex) {
                lastErrorCode = ex.errorCode();
                lastFailureReason = ex.getMessage();
                long backoffMillis = policy.backoffForAttempt(attemptNum).toMillis();
                DisbursementRecoveryAttempt failedAttempt = buildAttempt(
                        request.tenantId(),
                        recoveryId,
                        request.loanId(),
                        attemptNum,
                        DisbursementRecoveryAttemptOutcome.TRANSIENT_FAILURE,
                        lastErrorCode,
                        backoffMillis,
                        prevHash,
                        attemptTime
                );
                attempts.add(failedAttempt);
                prevHash = failedAttempt.entryHash();
                boolean opened = breaker.recordTransientFailure(
                        attemptTime,
                        policy.circuitBreakerFailureThreshold(),
                        policy.circuitOpenDuration()
                );
                if (opened) {
                    break;
                }
            } catch (DisbursementPermanentDownstreamException ex) {
                lastErrorCode = ex.errorCode();
                lastFailureReason = ex.getMessage();
                DisbursementRecoveryAttempt permAttempt = buildAttempt(
                        request.tenantId(),
                        recoveryId,
                        request.loanId(),
                        attemptNum,
                        DisbursementRecoveryAttemptOutcome.PERMANENT_FAILURE,
                        lastErrorCode,
                        0L,
                        prevHash,
                        attemptTime
                );
                attempts.add(permAttempt);
                break;
            }
        }

        Instant completionTime = Instant.now(clock);
        if (downstreamRef == null) {
            return persistDeadLetter(
                    recoveryId,
                    request,
                    fingerprint,
                    attempts,
                    lastErrorCode,
                    lastFailureReason,
                    completionTime
            );
        }

        return commitRecoveredDisbursementAtomically(
                recoveryId,
                request,
                fingerprint,
                downstreamRef,
                attempts,
                completionTime
        );
    }

    public DisbursementRecoveryOutcome replayDeadLetter(
            UUID tenantId,
            UUID deadLetterId,
            String actorRole,
            String correlationId
    ) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(deadLetterId, "deadLetterId must not be null");
        validateNonBlank(actorRole, "actorRole");
        validateNonBlank(correlationId, "correlationId");

        DisbursementRecoveryDeadLetterRecord dlq = loadTenantDeadLetterOrFail(tenantId, deadLetterId);
        DisbursementRecoveryRecord recoveryRecord = loadTenantRecoveryOrFail(tenantId, dlq.recoveryId());

        if (dlq.status() == DisbursementRecoveryStatus.RECOVERED) {
            return toReplayedOutcome(recoveryRecord);
        }
        if (dlq.status() == DisbursementRecoveryStatus.COMPENSATED) {
            throw new IllegalStateException("Dead-letter record already COMPENSATED: " + deadLetterId);
        }

        DisbursementAuditRequest originalRequest = dlq.originalRequest();
        validatePreFlightBeforeDownstream(originalRequest);

        TenantCircuitBreaker breaker = breakerFor(tenantId);
        Instant now = Instant.now(clock);
        if (breaker.evaluateState(now) == DisbursementCircuitBreakerState.OPEN) {
            throw new IllegalStateException("Downstream circuit breaker is still OPEN for tenant " + tenantId);
        }

        int nextAttemptNum = recoveryRecord.attemptsUsed() + 1;
        String prevHash = recoveryRecord.lastAttemptHash();
        try {
            String downstreamRef = downstreamGateway.notifyAndSyncDisbursement(originalRequest, nextAttemptNum);
            breaker.recordSuccess();

            Instant commitTime = Instant.now(clock);
            DisbursementRecoveryAttempt replaySuccessAttempt = buildAttempt(
                    tenantId,
                    recoveryRecord.recoveryId(),
                    recoveryRecord.loanId(),
                    nextAttemptNum,
                    DisbursementRecoveryAttemptOutcome.SUCCEEDED,
                    "",
                    0L,
                    prevHash,
                    commitTime
            );
            return commitDeadLetterRecoveryAtomically(
                    recoveryRecord,
                    dlq,
                    downstreamRef,
                    replaySuccessAttempt,
                    actorRole,
                    correlationId,
                    commitTime
            );
        } catch (DisbursementTransientDownstreamException ex) {
            long backoffMillis = policy.backoffForAttempt(nextAttemptNum).toMillis();
            breaker.recordTransientFailure(
                    now,
                    policy.circuitBreakerFailureThreshold(),
                    policy.circuitOpenDuration()
            );
            DisbursementRecoveryAttempt failedReplay = buildAttempt(
                    tenantId,
                    recoveryRecord.recoveryId(),
                    recoveryRecord.loanId(),
                    nextAttemptNum,
                    DisbursementRecoveryAttemptOutcome.TRANSIENT_FAILURE,
                    ex.errorCode(),
                    backoffMillis,
                    prevHash,
                    now
            );
            return updateDeadLetterAfterFailedReplayAtomically(
                    recoveryRecord,
                    dlq,
                    failedReplay,
                    ex.errorCode(),
                    ex.getMessage(),
                    now
            );
        } catch (DisbursementPermanentDownstreamException ex) {
            DisbursementRecoveryAttempt permReplay = buildAttempt(
                    tenantId,
                    recoveryRecord.recoveryId(),
                    recoveryRecord.loanId(),
                    nextAttemptNum,
                    DisbursementRecoveryAttemptOutcome.PERMANENT_FAILURE,
                    ex.errorCode(),
                    0L,
                    prevHash,
                    now
            );
            return updateDeadLetterAfterFailedReplayAtomically(
                    recoveryRecord,
                    dlq,
                    permReplay,
                    ex.errorCode(),
                    ex.getMessage(),
                    now
            );
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public DisbursementRecoveryOutcome compensateDeadLetter(
            UUID tenantId,
            UUID deadLetterId,
            String reason,
            String actorRole,
            String correlationId
    ) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(deadLetterId, "deadLetterId must not be null");
        validateNonBlank(reason, "reason");
        validateNonBlank(actorRole, "actorRole");
        validateNonBlank(correlationId, "correlationId");

        DisbursementRecoveryDeadLetterRecord dlq = loadTenantDeadLetterOrFail(tenantId, deadLetterId);
        DisbursementRecoveryRecord recoveryRecord = loadTenantRecoveryOrFail(tenantId, dlq.recoveryId());

        if (dlq.status() == DisbursementRecoveryStatus.COMPENSATED) {
            return toReplayedOutcome(recoveryRecord);
        }
        if (dlq.status() == DisbursementRecoveryStatus.RECOVERED) {
            throw new IllegalStateException("Cannot compensate an already RECOVERED dead-letter record: " + deadLetterId);
        }

        Instant now = Instant.now(clock);
        int nextAttemptNum = recoveryRecord.attemptsUsed() + 1;
        DisbursementRecoveryAttempt compensationAttempt = buildAttempt(
                tenantId,
                recoveryRecord.recoveryId(),
                recoveryRecord.loanId(),
                nextAttemptNum,
                DisbursementRecoveryAttemptOutcome.COMPENSATED,
                "COMPENSATED",
                0L,
                recoveryRecord.lastAttemptHash(),
                now
        );
        DisbursementRecoveryDeadLetterRecord updatedDlq = new DisbursementRecoveryDeadLetterRecord(
                dlq.deadLetterId(),
                dlq.tenantId(),
                dlq.recoveryId(),
                dlq.loanId(),
                dlq.originalRequest(),
                DisbursementRecoveryStatus.COMPENSATED,
                nextAttemptNum,
                "COMPENSATED",
                reason,
                dlq.downstreamReference(),
                dlq.createdAt(),
                now
        );
        DisbursementRecoveryRecord updatedRecovery = new DisbursementRecoveryRecord(
                recoveryRecord.recoveryId(),
                recoveryRecord.tenantId(),
                recoveryRecord.loanId(),
                recoveryRecord.idempotencyKey(),
                recoveryRecord.payloadFingerprint(),
                DisbursementRecoveryStatus.COMPENSATED,
                nextAttemptNum,
                recoveryRecord.downstreamReference(),
                null,
                updatedDlq,
                recoveryRecord.version() + 1L,
                compensationAttempt.entryHash(),
                recoveryRecord.createdAt(),
                now
        );
        DisbursementRecoveryOutboxEvent outboxEvent = buildOutboxEvent(
                updatedRecovery,
                actorRole,
                correlationId,
                reason,
                now
        );

        recoveryStore.commitRecoveryStateAtomically(
                updatedRecovery,
                List.of(compensationAttempt),
                updatedDlq,
                outboxEvent
        );

        return new DisbursementRecoveryOutcome(
                updatedRecovery.recoveryId(),
                updatedRecovery.tenantId(),
                updatedRecovery.loanId(),
                updatedRecovery.idempotencyKey(),
                updatedRecovery.status(),
                updatedRecovery.attemptsUsed(),
                false,
                updatedRecovery.downstreamReference(),
                null,
                updatedDlq,
                recoveryStore.findAttempts(tenantId, updatedRecovery.recoveryId()),
                outboxEvent
        );
    }

    @Transactional(readOnly = true)
    public DisbursementRecoveryVerificationReport verifyRecoveryAuditTrail(UUID tenantId, UUID recoveryId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(recoveryId, "recoveryId must not be null");

        DisbursementRecoveryRecord record = loadTenantRecoveryOrFail(tenantId, recoveryId);
        List<DisbursementRecoveryAttempt> attempts = recoveryStore.findAttempts(tenantId, recoveryId);

        boolean chainIntact = !attempts.isEmpty();
        String brokenReason = attempts.isEmpty() ? "no recovery attempts recorded" : "";
        String expectedPrevHash = DisbursementRecoveryAttempt.GENESIS_HASH;
        int expectedAttemptNum = 1;

        for (DisbursementRecoveryAttempt attempt : attempts) {
            if (attempt.attemptNumber() != expectedAttemptNum) {
                chainIntact = false;
                brokenReason = "attempt sequence gap at expected=" + expectedAttemptNum
                        + " actual=" + attempt.attemptNumber();
                break;
            }
            if (!expectedPrevHash.equals(attempt.previousHash())) {
                chainIntact = false;
                brokenReason = "previousHash mismatch at attempt=" + expectedAttemptNum;
                break;
            }
            String recomputed = DisbursementRecoveryAttempt.computeEntryHash(
                    attempt.tenantId(),
                    attempt.recoveryId(),
                    attempt.loanId(),
                    attempt.attemptNumber(),
                    attempt.outcome(),
                    attempt.errorCode(),
                    attempt.backoffMillis(),
                    attempt.previousHash(),
                    attempt.recordedAt()
            );
            if (!recomputed.equals(attempt.entryHash())) {
                chainIntact = false;
                brokenReason = "entry hash mismatch at attempt=" + expectedAttemptNum;
                break;
            }
            expectedPrevHash = attempt.entryHash();
            expectedAttemptNum += 1;
        }

        AuditChainVerificationReport ledgerReport =
                auditService.verifyAuditTrailAndReconcile(tenantId, record.loanId());
        boolean ledgerReconciled = record.status() == DisbursementRecoveryStatus.RECOVERED
                ? ledgerReport.reconciled()
                : ledgerReport.chainIntact()
                && !loadTenantLoanOrFail(tenantId, record.loanId()).disbursed()
                && ledgerReport.auditedDisbursedPrincipal().compareTo(BigDecimal.ZERO) == 0;

        if (chainIntact && !ledgerReconciled) {
            brokenReason = ledgerReport.brokenReason().isEmpty()
                    ? "ledger reconciliation failed"
                    : ledgerReport.brokenReason();
        }

        return new DisbursementRecoveryVerificationReport(
                tenantId,
                recoveryId,
                record.loanId(),
                record.status(),
                attempts.size(),
                chainIntact,
                ledgerReconciled,
                brokenReason
        );
    }

    @Transactional(readOnly = true)
    public DisbursementCircuitBreakerState currentCircuitState(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return breakerFor(tenantId).evaluateState(Instant.now(clock));
    }

    @Transactional(rollbackFor = Exception.class)
    protected DisbursementRecoveryOutcome commitRecoveredDisbursementAtomically(
            UUID recoveryId,
            DisbursementAuditRequest request,
            String fingerprint,
            String downstreamReference,
            List<DisbursementRecoveryAttempt> attempts,
            Instant now
    ) {
        DisbursementAuditReceipt receipt = auditService.recordAndExecuteDisbursement(request);
        AuditChainVerificationReport ledgerReport =
                auditService.verifyAuditTrailAndReconcile(request.tenantId(), request.loanId());
        if (!ledgerReport.reconciled()) {
            throw new IllegalStateException(
                    "Ledger reconciliation failed after disbursement recovery: " + ledgerReport.brokenReason()
            );
        }

        String lastHash = attempts.get(attempts.size() - 1).entryHash();
        DisbursementRecoveryRecord record = new DisbursementRecoveryRecord(
                recoveryId,
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                fingerprint,
                DisbursementRecoveryStatus.RECOVERED,
                attempts.size(),
                downstreamReference,
                receipt,
                null,
                1L,
                lastHash,
                now,
                now
        );
        DisbursementRecoveryOutboxEvent outboxEvent = buildOutboxEvent(
                record,
                request.actorRole(),
                request.correlationId(),
                "RECOVERED",
                now
        );

        recoveryStore.commitRecoveryStateAtomically(record, attempts, null, outboxEvent);

        return new DisbursementRecoveryOutcome(
                recoveryId,
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                DisbursementRecoveryStatus.RECOVERED,
                attempts.size(),
                false,
                downstreamReference,
                receipt,
                null,
                recoveryStore.findAttempts(request.tenantId(), recoveryId),
                outboxEvent
        );
    }

    @Transactional(rollbackFor = Exception.class)
    protected DisbursementRecoveryOutcome commitDeadLetterRecoveryAtomically(
            DisbursementRecoveryRecord existingRecord,
            DisbursementRecoveryDeadLetterRecord existingDlq,
            String downstreamReference,
            DisbursementRecoveryAttempt replaySuccessAttempt,
            String actorRole,
            String correlationId,
            Instant now
    ) {
        DisbursementAuditRequest originalRequest = existingDlq.originalRequest();
        DisbursementAuditReceipt receipt = auditService.recordAndExecuteDisbursement(originalRequest);
        AuditChainVerificationReport ledgerReport =
                auditService.verifyAuditTrailAndReconcile(originalRequest.tenantId(), originalRequest.loanId());
        if (!ledgerReport.reconciled()) {
            throw new IllegalStateException(
                    "Ledger reconciliation failed after dead-letter replay: " + ledgerReport.brokenReason()
            );
        }

        DisbursementRecoveryDeadLetterRecord updatedDlq = new DisbursementRecoveryDeadLetterRecord(
                existingDlq.deadLetterId(),
                existingDlq.tenantId(),
                existingDlq.recoveryId(),
                existingDlq.loanId(),
                existingDlq.originalRequest(),
                DisbursementRecoveryStatus.RECOVERED,
                replaySuccessAttempt.attemptNumber(),
                "",
                "RECOVERED_ON_REPLAY",
                downstreamReference,
                existingDlq.createdAt(),
                now
        );
        DisbursementRecoveryRecord updatedRecord = new DisbursementRecoveryRecord(
                existingRecord.recoveryId(),
                existingRecord.tenantId(),
                existingRecord.loanId(),
                existingRecord.idempotencyKey(),
                existingRecord.payloadFingerprint(),
                DisbursementRecoveryStatus.RECOVERED,
                replaySuccessAttempt.attemptNumber(),
                downstreamReference,
                receipt,
                updatedDlq,
                existingRecord.version() + 1L,
                replaySuccessAttempt.entryHash(),
                existingRecord.createdAt(),
                now
        );
        DisbursementRecoveryOutboxEvent outboxEvent = buildOutboxEvent(
                updatedRecord,
                actorRole,
                correlationId,
                "RECOVERED_ON_REPLAY",
                now
        );

        recoveryStore.commitRecoveryStateAtomically(
                updatedRecord,
                List.of(replaySuccessAttempt),
                updatedDlq,
                outboxEvent
        );

        return new DisbursementRecoveryOutcome(
                updatedRecord.recoveryId(),
                updatedRecord.tenantId(),
                updatedRecord.loanId(),
                updatedRecord.idempotencyKey(),
                DisbursementRecoveryStatus.RECOVERED,
                updatedRecord.attemptsUsed(),
                false,
                downstreamReference,
                receipt,
                updatedDlq,
                recoveryStore.findAttempts(updatedRecord.tenantId(), updatedRecord.recoveryId()),
                outboxEvent
        );
    }

    @Transactional(rollbackFor = Exception.class)
    protected DisbursementRecoveryOutcome persistDeadLetter(
            UUID recoveryId,
            DisbursementAuditRequest request,
            String fingerprint,
            List<DisbursementRecoveryAttempt> attempts,
            String lastErrorCode,
            String failureReason,
            Instant now
    ) {
        String lastHash = attempts.get(attempts.size() - 1).entryHash();
        DisbursementRecoveryDeadLetterRecord dlq = new DisbursementRecoveryDeadLetterRecord(
                UUID.randomUUID(),
                request.tenantId(),
                recoveryId,
                request.loanId(),
                request,
                DisbursementRecoveryStatus.DEAD_LETTERED,
                attempts.size(),
                lastErrorCode,
                failureReason,
                null,
                now,
                now
        );
        DisbursementRecoveryRecord record = new DisbursementRecoveryRecord(
                recoveryId,
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                fingerprint,
                DisbursementRecoveryStatus.DEAD_LETTERED,
                attempts.size(),
                null,
                null,
                dlq,
                1L,
                lastHash,
                now,
                now
        );
        DisbursementRecoveryOutboxEvent outboxEvent = buildOutboxEvent(
                record,
                request.actorRole(),
                request.correlationId(),
                lastErrorCode,
                now
        );

        recoveryStore.commitRecoveryStateAtomically(record, attempts, dlq, outboxEvent);

        return new DisbursementRecoveryOutcome(
                recoveryId,
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                DisbursementRecoveryStatus.DEAD_LETTERED,
                attempts.size(),
                false,
                null,
                null,
                dlq,
                recoveryStore.findAttempts(request.tenantId(), recoveryId),
                outboxEvent
        );
    }

    @Transactional(rollbackFor = Exception.class)
    protected DisbursementRecoveryOutcome updateDeadLetterAfterFailedReplayAtomically(
            DisbursementRecoveryRecord existingRecord,
            DisbursementRecoveryDeadLetterRecord existingDlq,
            DisbursementRecoveryAttempt failedAttempt,
            String errorCode,
            String failureReason,
            Instant now
    ) {
        DisbursementRecoveryDeadLetterRecord updatedDlq = new DisbursementRecoveryDeadLetterRecord(
                existingDlq.deadLetterId(),
                existingDlq.tenantId(),
                existingDlq.recoveryId(),
                existingDlq.loanId(),
                existingDlq.originalRequest(),
                DisbursementRecoveryStatus.DEAD_LETTERED,
                failedAttempt.attemptNumber(),
                errorCode,
                failureReason,
                null,
                existingDlq.createdAt(),
                now
        );
        DisbursementRecoveryRecord updatedRecord = new DisbursementRecoveryRecord(
                existingRecord.recoveryId(),
                existingRecord.tenantId(),
                existingRecord.loanId(),
                existingRecord.idempotencyKey(),
                existingRecord.payloadFingerprint(),
                DisbursementRecoveryStatus.DEAD_LETTERED,
                failedAttempt.attemptNumber(),
                null,
                null,
                updatedDlq,
                existingRecord.version() + 1L,
                failedAttempt.entryHash(),
                existingRecord.createdAt(),
                now
        );
        DisbursementRecoveryOutboxEvent outboxEvent = buildOutboxEvent(
                updatedRecord,
                existingDlq.originalRequest().actorRole(),
                existingDlq.originalRequest().correlationId(),
                errorCode,
                now
        );

        recoveryStore.commitRecoveryStateAtomically(
                updatedRecord,
                List.of(failedAttempt),
                updatedDlq,
                outboxEvent
        );

        return new DisbursementRecoveryOutcome(
                updatedRecord.recoveryId(),
                updatedRecord.tenantId(),
                updatedRecord.loanId(),
                updatedRecord.idempotencyKey(),
                DisbursementRecoveryStatus.DEAD_LETTERED,
                updatedRecord.attemptsUsed(),
                false,
                null,
                null,
                updatedDlq,
                recoveryStore.findAttempts(updatedRecord.tenantId(), updatedRecord.recoveryId()),
                outboxEvent
        );
    }

    private void validatePreFlightBeforeDownstream(DisbursementAuditRequest request) {
        DisbursementAuditLedgerState loan = loadTenantLoanOrFail(request.tenantId(), request.loanId());
        if (loan.disbursed()) {
            throw new IllegalStateException("Loan is already disbursed: " + request.loanId());
        }
        BigDecimal normalizedAmount = scale(request.principalAmount());
        BigDecimal approvedAmount = scale(loan.approvedPrincipal());
        if (normalizedAmount.compareTo(approvedAmount) != 0) {
            throw new IllegalArgumentException(
                    "Requested principal " + normalizedAmount + " does not match approved principal " + approvedAmount
            );
        }
        if (!loan.currency().equals(request.currency())) {
            throw new IllegalArgumentException(
                    "Requested currency " + request.currency() + " does not match loan currency " + loan.currency()
            );
        }
        if (loan.version() != request.expectedVersion()) {
            throw new OptimisticLockingFailureException(
                    "Stale loan version: expected " + request.expectedVersion() + " but found " + loan.version()
            );
        }
    }

    private DisbursementAuditLedgerState loadTenantLoanOrFail(UUID tenantId, UUID loanId) {
        Optional<DisbursementAuditLedgerState> optionalLoan = auditStore.findLoan(tenantId, loanId);
        if (optionalLoan.isEmpty()) {
            if (auditStore.existsLoanInAnyTenant(loanId)) {
                throw new SecurityException("Cross-tenant access denied for loan " + loanId);
            }
            throw new IllegalArgumentException("Loan not found: " + loanId);
        }
        return optionalLoan.get();
    }

    private DisbursementRecoveryOutcome toReplayedOutcome(DisbursementRecoveryRecord existing) {
        List<DisbursementRecoveryAttempt> attempts = recoveryStore.findAttempts(existing.tenantId(), existing.recoveryId());
        List<DisbursementRecoveryOutboxEvent> outboxEvents = recoveryStore.findOutboxEvents(existing.tenantId());
        DisbursementRecoveryOutboxEvent latestEvent = null;
        for (int i = outboxEvents.size() - 1; i >= 0; i--) {
            if (outboxEvents.get(i).recoveryId().equals(existing.recoveryId())) {
                latestEvent = outboxEvents.get(i);
                break;
            }
        }
        return new DisbursementRecoveryOutcome(
                existing.recoveryId(),
                existing.tenantId(),
                existing.loanId(),
                existing.idempotencyKey(),
                existing.status(),
                existing.attemptsUsed(),
                true,
                existing.downstreamReference(),
                existing.disbursementReceipt(),
                existing.deadLetterRecord(),
                attempts,
                latestEvent
        );
    }

    private DisbursementRecoveryRecord loadTenantRecoveryOrFail(UUID tenantId, UUID recoveryId) {
        Optional<DisbursementRecoveryRecord> found = recoveryStore.findRecovery(tenantId, recoveryId);
        if (found.isEmpty()) {
            if (recoveryStore.existsRecoveryInAnyTenant(recoveryId)) {
                throw new SecurityException("Cross-tenant access denied for recovery " + recoveryId);
            }
            throw new IllegalArgumentException("Recovery record not found: " + recoveryId);
        }
        return found.get();
    }

    private DisbursementRecoveryDeadLetterRecord loadTenantDeadLetterOrFail(UUID tenantId, UUID deadLetterId) {
        Optional<DisbursementRecoveryDeadLetterRecord> found = recoveryStore.findDeadLetter(tenantId, deadLetterId);
        if (found.isEmpty()) {
            if (recoveryStore.existsDeadLetterInAnyTenant(deadLetterId)) {
                throw new SecurityException("Cross-tenant access denied for dead-letter " + deadLetterId);
            }
            throw new IllegalArgumentException("Dead-letter record not found: " + deadLetterId);
        }
        return found.get();
    }

    private TenantCircuitBreaker breakerFor(UUID tenantId) {
        return breakersByTenant.computeIfAbsent(tenantId, ignored -> new TenantCircuitBreaker());
    }

    private static DisbursementRecoveryAttempt buildAttempt(
            UUID tenantId,
            UUID recoveryId,
            UUID loanId,
            int attemptNumber,
            DisbursementRecoveryAttemptOutcome outcome,
            String errorCode,
            long backoffMillis,
            String previousHash,
            Instant recordedAt
    ) {
        String entryHash = DisbursementRecoveryAttempt.computeEntryHash(
                tenantId,
                recoveryId,
                loanId,
                attemptNumber,
                outcome,
                errorCode,
                backoffMillis,
                previousHash,
                recordedAt
        );
        return new DisbursementRecoveryAttempt(
                UUID.randomUUID(),
                tenantId,
                recoveryId,
                loanId,
                attemptNumber,
                outcome,
                errorCode,
                backoffMillis,
                previousHash,
                entryHash,
                recordedAt
        );
    }

    private static DisbursementRecoveryOutboxEvent buildOutboxEvent(
            DisbursementRecoveryRecord record,
            String actorRole,
            String correlationId,
            String detail,
            Instant now
    ) {
        String payloadJson = String.format(
                "{\"recoveryId\":\"%s\",\"tenantId\":\"%s\",\"loanId\":\"%s\",\"idempotencyKey\":\"%s\",\"status\":\"%s\",\"attemptsUsed\":%d,\"downstreamReference\":\"%s\",\"actorRole\":\"%s\",\"correlationId\":\"%s\",\"detail\":\"%s\",\"version\":%d,\"lastAttemptHash\":\"%s\"}",
                record.recoveryId(),
                record.tenantId(),
                record.loanId(),
                record.idempotencyKey(),
                record.status().name(),
                record.attemptsUsed(),
                record.downstreamReference() == null ? "" : record.downstreamReference(),
                actorRole,
                correlationId,
                detail.replace("\"", "'"),
                record.version(),
                record.lastAttemptHash()
        );
        return new DisbursementRecoveryOutboxEvent(
                UUID.randomUUID(),
                record.tenantId(),
                record.recoveryId(),
                record.loanId(),
                DisbursementRecoveryOutboxEvent.EVENT_TYPE,
                payloadJson,
                now
        );
    }

    private static void validateNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
    }

    private static BigDecimal scale(BigDecimal value) {
        return value.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);
    }

    private static String payloadFingerprint(DisbursementAuditRequest request) {
        String canonical = String.join(
                "|",
                request.tenantId().toString(),
                request.loanId().toString(),
                scale(request.principalAmount()).toPlainString(),
                request.currency(),
                request.actorRole()
        );
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private static final class TenantCircuitBreaker {
        private int consecutiveFailures;
        private Instant openUntil;

        synchronized DisbursementCircuitBreakerState evaluateState(Instant now) {
            if (openUntil == null) {
                return DisbursementCircuitBreakerState.CLOSED;
            }
            if (now.isBefore(openUntil)) {
                return DisbursementCircuitBreakerState.OPEN;
            }
            return DisbursementCircuitBreakerState.HALF_OPEN;
        }

        synchronized boolean recordTransientFailure(
                Instant now,
                int failureThreshold,
                Duration openDuration
        ) {
            if (openUntil != null && !now.isBefore(openUntil)) {
                openUntil = now.plus(openDuration);
                consecutiveFailures = failureThreshold;
                return true;
            }
            consecutiveFailures += 1;
            if (consecutiveFailures >= failureThreshold) {
                openUntil = now.plus(openDuration);
                return true;
            }
            return false;
        }

        synchronized void recordSuccess() {
            consecutiveFailures = 0;
            openUntil = null;
        }
    }
}
