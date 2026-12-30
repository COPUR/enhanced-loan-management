package com.loanmanagement.runtime.repayment.recovery;

import com.loanmanagement.runtime.repayment.audit.RepaymentAuditConflictException;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditLedgerState;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditReceipt;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditRequest;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditStore;
import com.loanmanagement.runtime.repayment.audit.RepaymentAuditVerificationReport;
import com.loanmanagement.runtime.repayment.audit.RepaymentBalanceDriftException;
import com.loanmanagement.runtime.repayment.audit.RepaymentLedgerStatus;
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
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Single-domain BIAN loan repayment schedule reconciliation recovery service.
 * Enforces fail-closed pre-flight balance/policy guards before any downstream call,
 * bounded retries with deterministic exponential backoff, per-tenant circuit breaking
 * (CLOSED -> OPEN -> HALF_OPEN -> CLOSED), dead-letter quarantine with replay and
 * idempotent compensation, SHA-256 hash-chained attempt trails, and atomic single-domain
 * ledger + reconciliation + transactional outbox commits.
 */
public class RepaymentReconciliationRecoveryService {

    private static final int MONEY_SCALE = 2;
    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);

    private final RepaymentReconciliationAuditTrailService reconciliationService;
    private final RepaymentAuditStore auditStore;
    private final RepaymentRecoveryStore recoveryStore;
    private final RepaymentDownstreamGateway downstreamGateway;
    private final RepaymentRecoveryPolicy policy;
    private final Clock clock;
    private final Map<UUID, TenantCircuitBreaker> breakersByTenant = new ConcurrentHashMap<>();

    public RepaymentReconciliationRecoveryService(
            RepaymentReconciliationAuditTrailService reconciliationService,
            RepaymentAuditStore auditStore,
            RepaymentRecoveryStore recoveryStore,
            RepaymentDownstreamGateway downstreamGateway,
            RepaymentRecoveryPolicy policy,
            Clock clock
    ) {
        this.reconciliationService = Objects.requireNonNull(reconciliationService, "reconciliationService must not be null");
        this.auditStore = Objects.requireNonNull(auditStore, "auditStore must not be null");
        this.recoveryStore = Objects.requireNonNull(recoveryStore, "recoveryStore must not be null");
        this.downstreamGateway = Objects.requireNonNull(downstreamGateway, "downstreamGateway must not be null");
        this.policy = Objects.requireNonNull(policy, "policy must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    public RepaymentRecoveryOutcome executeWithRecovery(RepaymentAuditRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        String fingerprint = payloadFingerprint(request);

        Optional<RepaymentRecoveryRecord> existingOpt =
                recoveryStore.findByIdempotencyKey(request.tenantId(), request.idempotencyKey());
        if (existingOpt.isPresent()) {
            RepaymentRecoveryRecord existing = existingOpt.get();
            if (!existing.payloadFingerprint().equals(fingerprint)) {
                throw new RepaymentAuditConflictException(
                        "Idempotency key reused with conflicting payload: " + request.idempotencyKey()
                );
            }
            return toReplayedOutcome(existing);
        }

        // Pre-flight fail-closed domain, tenant, version, balance drift, and overpayment checks
        // run before any outbound downstream synchronization call.
        validatePreFlightBeforeDownstream(request);

        UUID recoveryId = UUID.randomUUID();
        TenantCircuitBreaker breaker = breakerFor(request.tenantId());
        CircuitBreakerState initialState = breaker.evaluateState(Instant.now(clock));

        if (initialState == CircuitBreakerState.OPEN) {
            Instant now = Instant.now(clock);
            RepaymentRecoveryAttempt attempt = buildAttempt(
                    request.tenantId(),
                    recoveryId,
                    request.loanId(),
                    1,
                    RepaymentRecoveryAttemptOutcome.CIRCUIT_OPEN_REJECTED,
                    "CIRCUIT_BREAKER_OPEN",
                    0L,
                    RepaymentRecoveryAttempt.GENESIS_HASH,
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

        List<RepaymentRecoveryAttempt> attempts = new ArrayList<>();
        String prevHash = RepaymentRecoveryAttempt.GENESIS_HASH;
        String lastErrorCode = "";
        String lastFailureReason = "";
        String downstreamRef = null;

        for (int attemptNum = 1; attemptNum <= policy.maxAttempts(); attemptNum++) {
            Instant attemptTime = Instant.now(clock);
            try {
                downstreamRef = downstreamGateway.notifyAndSyncRepayment(request, attemptNum);
                breaker.recordSuccess();
                RepaymentRecoveryAttempt succeededAttempt = buildAttempt(
                        request.tenantId(),
                        recoveryId,
                        request.loanId(),
                        attemptNum,
                        RepaymentRecoveryAttemptOutcome.SUCCEEDED,
                        "",
                        0L,
                        prevHash,
                        attemptTime
                );
                attempts.add(succeededAttempt);
                break;
            } catch (TransientDownstreamException ex) {
                lastErrorCode = ex.errorCode();
                lastFailureReason = ex.getMessage();
                long backoffMillis = policy.backoffForAttempt(attemptNum).toMillis();
                RepaymentRecoveryAttempt failedAttempt = buildAttempt(
                        request.tenantId(),
                        recoveryId,
                        request.loanId(),
                        attemptNum,
                        RepaymentRecoveryAttemptOutcome.TRANSIENT_FAILURE,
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
            } catch (PermanentDownstreamException ex) {
                lastErrorCode = ex.errorCode();
                lastFailureReason = ex.getMessage();
                RepaymentRecoveryAttempt permAttempt = buildAttempt(
                        request.tenantId(),
                        recoveryId,
                        request.loanId(),
                        attemptNum,
                        RepaymentRecoveryAttemptOutcome.PERMANENT_FAILURE,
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

        return commitRecoveredRepaymentAtomically(
                recoveryId,
                request,
                fingerprint,
                downstreamRef,
                attempts,
                completionTime
        );
    }

    public RepaymentRecoveryOutcome replayDeadLetter(
            UUID tenantId,
            UUID deadLetterId,
            String actorRole,
            String correlationId
    ) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(deadLetterId, "deadLetterId must not be null");
        validateNonBlank(actorRole, "actorRole");
        validateNonBlank(correlationId, "correlationId");

        RepaymentRecoveryDeadLetterRecord dlq = loadTenantDeadLetterOrFail(tenantId, deadLetterId);
        RepaymentRecoveryRecord recoveryRecord = loadTenantRecoveryOrFail(tenantId, dlq.recoveryId());

        if (dlq.status() == RepaymentRecoveryStatus.RECOVERED) {
            return toReplayedOutcome(recoveryRecord);
        }
        if (dlq.status() == RepaymentRecoveryStatus.COMPENSATED) {
            throw new IllegalStateException("Dead-letter record already COMPENSATED: " + deadLetterId);
        }

        RepaymentAuditRequest originalRequest = dlq.originalRequest();
        validatePreFlightBeforeDownstream(originalRequest);

        TenantCircuitBreaker breaker = breakerFor(tenantId);
        Instant now = Instant.now(clock);
        if (breaker.evaluateState(now) == CircuitBreakerState.OPEN) {
            throw new IllegalStateException("Downstream circuit breaker is still OPEN for tenant " + tenantId);
        }

        int nextAttemptNum = recoveryRecord.attemptsUsed() + 1;
        String prevHash = recoveryRecord.lastAttemptHash();
        try {
            String downstreamRef = downstreamGateway.notifyAndSyncRepayment(originalRequest, nextAttemptNum);
            breaker.recordSuccess();

            Instant commitTime = Instant.now(clock);
            RepaymentRecoveryAttempt replaySuccessAttempt = buildAttempt(
                    tenantId,
                    recoveryRecord.recoveryId(),
                    recoveryRecord.loanId(),
                    nextAttemptNum,
                    RepaymentRecoveryAttemptOutcome.SUCCEEDED,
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
        } catch (TransientDownstreamException ex) {
            long backoffMillis = policy.backoffForAttempt(nextAttemptNum).toMillis();
            breaker.recordTransientFailure(
                    now,
                    policy.circuitBreakerFailureThreshold(),
                    policy.circuitOpenDuration()
            );
            RepaymentRecoveryAttempt failedReplay = buildAttempt(
                    tenantId,
                    recoveryRecord.recoveryId(),
                    recoveryRecord.loanId(),
                    nextAttemptNum,
                    RepaymentRecoveryAttemptOutcome.TRANSIENT_FAILURE,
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
        } catch (PermanentDownstreamException ex) {
            RepaymentRecoveryAttempt permReplay = buildAttempt(
                    tenantId,
                    recoveryRecord.recoveryId(),
                    recoveryRecord.loanId(),
                    nextAttemptNum,
                    RepaymentRecoveryAttemptOutcome.PERMANENT_FAILURE,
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
    public RepaymentRecoveryOutcome compensateDeadLetter(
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

        RepaymentRecoveryDeadLetterRecord dlq = loadTenantDeadLetterOrFail(tenantId, deadLetterId);
        RepaymentRecoveryRecord recoveryRecord = loadTenantRecoveryOrFail(tenantId, dlq.recoveryId());

        if (dlq.status() == RepaymentRecoveryStatus.COMPENSATED) {
            return toReplayedOutcome(recoveryRecord);
        }
        if (dlq.status() == RepaymentRecoveryStatus.RECOVERED) {
            throw new IllegalStateException("Cannot compensate an already RECOVERED dead-letter record: " + deadLetterId);
        }

        Instant now = Instant.now(clock);
        int nextAttemptNum = recoveryRecord.attemptsUsed() + 1;
        RepaymentRecoveryAttempt compensationAttempt = buildAttempt(
                tenantId,
                recoveryRecord.recoveryId(),
                recoveryRecord.loanId(),
                nextAttemptNum,
                RepaymentRecoveryAttemptOutcome.COMPENSATED,
                "COMPENSATED",
                0L,
                recoveryRecord.lastAttemptHash(),
                now
        );
        RepaymentRecoveryDeadLetterRecord updatedDlq = new RepaymentRecoveryDeadLetterRecord(
                dlq.deadLetterId(),
                dlq.tenantId(),
                dlq.recoveryId(),
                dlq.loanId(),
                dlq.originalRequest(),
                RepaymentRecoveryStatus.COMPENSATED,
                nextAttemptNum,
                "COMPENSATED",
                reason,
                dlq.downstreamReference(),
                dlq.createdAt(),
                now
        );
        RepaymentRecoveryRecord updatedRecovery = new RepaymentRecoveryRecord(
                recoveryRecord.recoveryId(),
                recoveryRecord.tenantId(),
                recoveryRecord.loanId(),
                recoveryRecord.idempotencyKey(),
                recoveryRecord.payloadFingerprint(),
                RepaymentRecoveryStatus.COMPENSATED,
                nextAttemptNum,
                recoveryRecord.downstreamReference(),
                null,
                updatedDlq,
                recoveryRecord.version() + 1L,
                compensationAttempt.entryHash(),
                recoveryRecord.createdAt(),
                now
        );
        RepaymentRecoveryOutboxEvent outboxEvent = buildOutboxEvent(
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

        return new RepaymentRecoveryOutcome(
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
    public RepaymentRecoveryVerificationReport verifyRecoveryAuditTrail(UUID tenantId, UUID recoveryId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(recoveryId, "recoveryId must not be null");

        RepaymentRecoveryRecord record = loadTenantRecoveryOrFail(tenantId, recoveryId);
        List<RepaymentRecoveryAttempt> attempts = recoveryStore.findAttempts(tenantId, recoveryId);

        boolean chainIntact = !attempts.isEmpty();
        String brokenReason = attempts.isEmpty() ? "no recovery attempts recorded" : "";
        String expectedPrevHash = RepaymentRecoveryAttempt.GENESIS_HASH;
        int expectedAttemptNum = 1;

        for (RepaymentRecoveryAttempt attempt : attempts) {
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
            String recomputed = RepaymentRecoveryAttempt.computeEntryHash(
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

        RepaymentAuditVerificationReport ledgerReport =
                reconciliationService.verifyAuditTrailAndReconcile(tenantId, record.loanId());
        boolean ledgerReconciled = record.status() == RepaymentRecoveryStatus.RECOVERED
                ? ledgerReport.reconciled()
                : ledgerReport.chainIntact()
                && ledgerReport.scheduleBalanced()
                && ledgerReport.principalVariance().compareTo(ZERO) == 0
                && ledgerReport.interestVariance().compareTo(ZERO) == 0;

        if (chainIntact && !ledgerReconciled) {
            brokenReason = ledgerReport.brokenReason().isEmpty()
                    ? "ledger reconciliation failed"
                    : ledgerReport.brokenReason();
        }

        return new RepaymentRecoveryVerificationReport(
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
    public CircuitBreakerState currentCircuitState(UUID tenantId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        return breakerFor(tenantId).evaluateState(Instant.now(clock));
    }

    @Transactional(rollbackFor = Exception.class)
    protected RepaymentRecoveryOutcome commitRecoveredRepaymentAtomically(
            UUID recoveryId,
            RepaymentAuditRequest request,
            String fingerprint,
            String downstreamReference,
            List<RepaymentRecoveryAttempt> attempts,
            Instant now
    ) {
        RepaymentAuditReceipt receipt = reconciliationService.recordAndApplyRepayment(request);
        RepaymentAuditVerificationReport ledgerReport =
                reconciliationService.verifyAuditTrailAndReconcile(request.tenantId(), request.loanId());
        if (!ledgerReport.reconciled()) {
            throw new RepaymentBalanceDriftException(
                    "POST_RECOVERY_RECONCILIATION_FAILED",
                    "Ledger reconciliation failed after recovery: " + ledgerReport.brokenReason()
            );
        }

        String lastHash = attempts.get(attempts.size() - 1).entryHash();
        RepaymentRecoveryRecord record = new RepaymentRecoveryRecord(
                recoveryId,
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                fingerprint,
                RepaymentRecoveryStatus.RECOVERED,
                attempts.size(),
                downstreamReference,
                receipt,
                null,
                1L,
                lastHash,
                now,
                now
        );
        RepaymentRecoveryOutboxEvent outboxEvent = buildOutboxEvent(
                record,
                request.actorRole(),
                request.correlationId(),
                "RECOVERED",
                now
        );

        recoveryStore.commitRecoveryStateAtomically(record, attempts, null, outboxEvent);

        return new RepaymentRecoveryOutcome(
                recoveryId,
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                RepaymentRecoveryStatus.RECOVERED,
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
    protected RepaymentRecoveryOutcome commitDeadLetterRecoveryAtomically(
            RepaymentRecoveryRecord existingRecord,
            RepaymentRecoveryDeadLetterRecord existingDlq,
            String downstreamReference,
            RepaymentRecoveryAttempt replaySuccessAttempt,
            String actorRole,
            String correlationId,
            Instant now
    ) {
        RepaymentAuditRequest originalRequest = existingDlq.originalRequest();
        RepaymentAuditReceipt receipt = reconciliationService.recordAndApplyRepayment(originalRequest);
        RepaymentAuditVerificationReport ledgerReport =
                reconciliationService.verifyAuditTrailAndReconcile(originalRequest.tenantId(), originalRequest.loanId());
        if (!ledgerReport.reconciled()) {
            throw new RepaymentBalanceDriftException(
                    "POST_RECOVERY_RECONCILIATION_FAILED",
                    "Ledger reconciliation failed after dead-letter replay: " + ledgerReport.brokenReason()
            );
        }

        RepaymentRecoveryDeadLetterRecord updatedDlq = new RepaymentRecoveryDeadLetterRecord(
                existingDlq.deadLetterId(),
                existingDlq.tenantId(),
                existingDlq.recoveryId(),
                existingDlq.loanId(),
                existingDlq.originalRequest(),
                RepaymentRecoveryStatus.RECOVERED,
                replaySuccessAttempt.attemptNumber(),
                "",
                "RECOVERED_ON_REPLAY",
                downstreamReference,
                existingDlq.createdAt(),
                now
        );
        RepaymentRecoveryRecord updatedRecord = new RepaymentRecoveryRecord(
                existingRecord.recoveryId(),
                existingRecord.tenantId(),
                existingRecord.loanId(),
                existingRecord.idempotencyKey(),
                existingRecord.payloadFingerprint(),
                RepaymentRecoveryStatus.RECOVERED,
                replaySuccessAttempt.attemptNumber(),
                downstreamReference,
                receipt,
                updatedDlq,
                existingRecord.version() + 1L,
                replaySuccessAttempt.entryHash(),
                existingRecord.createdAt(),
                now
        );
        RepaymentRecoveryOutboxEvent outboxEvent = buildOutboxEvent(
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

        return new RepaymentRecoveryOutcome(
                updatedRecord.recoveryId(),
                updatedRecord.tenantId(),
                updatedRecord.loanId(),
                updatedRecord.idempotencyKey(),
                RepaymentRecoveryStatus.RECOVERED,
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
    protected RepaymentRecoveryOutcome persistDeadLetter(
            UUID recoveryId,
            RepaymentAuditRequest request,
            String fingerprint,
            List<RepaymentRecoveryAttempt> attempts,
            String lastErrorCode,
            String failureReason,
            Instant now
    ) {
        String lastHash = attempts.get(attempts.size() - 1).entryHash();
        RepaymentRecoveryDeadLetterRecord dlq = new RepaymentRecoveryDeadLetterRecord(
                UUID.randomUUID(),
                request.tenantId(),
                recoveryId,
                request.loanId(),
                request,
                RepaymentRecoveryStatus.DEAD_LETTERED,
                attempts.size(),
                lastErrorCode,
                failureReason,
                null,
                now,
                now
        );
        RepaymentRecoveryRecord record = new RepaymentRecoveryRecord(
                recoveryId,
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                fingerprint,
                RepaymentRecoveryStatus.DEAD_LETTERED,
                attempts.size(),
                null,
                null,
                dlq,
                1L,
                lastHash,
                now,
                now
        );
        RepaymentRecoveryOutboxEvent outboxEvent = buildOutboxEvent(
                record,
                request.actorRole(),
                request.correlationId(),
                lastErrorCode,
                now
        );

        recoveryStore.commitRecoveryStateAtomically(record, attempts, dlq, outboxEvent);

        return new RepaymentRecoveryOutcome(
                recoveryId,
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                RepaymentRecoveryStatus.DEAD_LETTERED,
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
    protected RepaymentRecoveryOutcome updateDeadLetterAfterFailedReplayAtomically(
            RepaymentRecoveryRecord existingRecord,
            RepaymentRecoveryDeadLetterRecord existingDlq,
            RepaymentRecoveryAttempt failedAttempt,
            String errorCode,
            String failureReason,
            Instant now
    ) {
        RepaymentRecoveryDeadLetterRecord updatedDlq = new RepaymentRecoveryDeadLetterRecord(
                existingDlq.deadLetterId(),
                existingDlq.tenantId(),
                existingDlq.recoveryId(),
                existingDlq.loanId(),
                existingDlq.originalRequest(),
                RepaymentRecoveryStatus.DEAD_LETTERED,
                failedAttempt.attemptNumber(),
                errorCode,
                failureReason,
                null,
                existingDlq.createdAt(),
                now
        );
        RepaymentRecoveryRecord updatedRecord = new RepaymentRecoveryRecord(
                existingRecord.recoveryId(),
                existingRecord.tenantId(),
                existingRecord.loanId(),
                existingRecord.idempotencyKey(),
                existingRecord.payloadFingerprint(),
                RepaymentRecoveryStatus.DEAD_LETTERED,
                failedAttempt.attemptNumber(),
                null,
                null,
                updatedDlq,
                existingRecord.version() + 1L,
                failedAttempt.entryHash(),
                existingRecord.createdAt(),
                now
        );
        RepaymentRecoveryOutboxEvent outboxEvent = buildOutboxEvent(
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

        return new RepaymentRecoveryOutcome(
                updatedRecord.recoveryId(),
                updatedRecord.tenantId(),
                updatedRecord.loanId(),
                updatedRecord.idempotencyKey(),
                RepaymentRecoveryStatus.DEAD_LETTERED,
                updatedRecord.attemptsUsed(),
                false,
                null,
                null,
                updatedDlq,
                recoveryStore.findAttempts(updatedRecord.tenantId(), updatedRecord.recoveryId()),
                outboxEvent
        );
    }

    private void validatePreFlightBeforeDownstream(RepaymentAuditRequest request) {
        Optional<RepaymentAuditLedgerState> optionalLoan = auditStore.findLoan(request.tenantId(), request.loanId());
        if (optionalLoan.isEmpty()) {
            if (auditStore.existsLoanInAnyTenant(request.loanId())) {
                throw new SecurityException("Cross-tenant access denied for loan " + request.loanId());
            }
            throw new IllegalArgumentException("Loan not found: " + request.loanId());
        }
        RepaymentAuditLedgerState loan = optionalLoan.get();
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
                    "Stale loan version: expected " + request.expectedVersion() + " but found " + loan.version()
            );
        }
        RepaymentAuditVerificationReport preReport =
                reconciliationService.verifyAuditTrailAndReconcile(request.tenantId(), request.loanId());
        if (!preReport.scheduleBalanced()) {
            throw new RepaymentBalanceDriftException("PRE_REPAYMENT_BALANCE_DRIFT", preReport.brokenReason());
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

    private RepaymentRecoveryOutcome toReplayedOutcome(RepaymentRecoveryRecord existing) {
        List<RepaymentRecoveryAttempt> attempts = recoveryStore.findAttempts(existing.tenantId(), existing.recoveryId());
        List<RepaymentRecoveryOutboxEvent> outboxEvents = recoveryStore.findOutboxEvents(existing.tenantId());
        RepaymentRecoveryOutboxEvent latestEvent = null;
        for (int i = outboxEvents.size() - 1; i >= 0; i--) {
            if (outboxEvents.get(i).recoveryId().equals(existing.recoveryId())) {
                latestEvent = outboxEvents.get(i);
                break;
            }
        }
        return new RepaymentRecoveryOutcome(
                existing.recoveryId(),
                existing.tenantId(),
                existing.loanId(),
                existing.idempotencyKey(),
                existing.status(),
                existing.attemptsUsed(),
                true,
                existing.downstreamReference(),
                existing.repaymentReceipt(),
                existing.deadLetterRecord(),
                attempts,
                latestEvent
        );
    }

    private RepaymentRecoveryRecord loadTenantRecoveryOrFail(UUID tenantId, UUID recoveryId) {
        Optional<RepaymentRecoveryRecord> found = recoveryStore.findRecovery(tenantId, recoveryId);
        if (found.isEmpty()) {
            if (recoveryStore.existsRecoveryInAnyTenant(recoveryId)) {
                throw new SecurityException("Cross-tenant access denied for recovery " + recoveryId);
            }
            throw new IllegalArgumentException("Recovery record not found: " + recoveryId);
        }
        return found.get();
    }

    private RepaymentRecoveryDeadLetterRecord loadTenantDeadLetterOrFail(UUID tenantId, UUID deadLetterId) {
        Optional<RepaymentRecoveryDeadLetterRecord> found = recoveryStore.findDeadLetter(tenantId, deadLetterId);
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

    private static RepaymentRecoveryAttempt buildAttempt(
            UUID tenantId,
            UUID recoveryId,
            UUID loanId,
            int attemptNumber,
            RepaymentRecoveryAttemptOutcome outcome,
            String errorCode,
            long backoffMillis,
            String previousHash,
            Instant recordedAt
    ) {
        String entryHash = RepaymentRecoveryAttempt.computeEntryHash(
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
        return new RepaymentRecoveryAttempt(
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

    private static RepaymentRecoveryOutboxEvent buildOutboxEvent(
            RepaymentRecoveryRecord record,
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
        return new RepaymentRecoveryOutboxEvent(
                UUID.randomUUID(),
                record.tenantId(),
                record.recoveryId(),
                record.loanId(),
                RepaymentRecoveryOutboxEvent.EVENT_TYPE,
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
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private static final class TenantCircuitBreaker {
        private int consecutiveFailures;
        private Instant openUntil;

        synchronized CircuitBreakerState evaluateState(Instant now) {
            if (openUntil == null) {
                return CircuitBreakerState.CLOSED;
            }
            if (now.isBefore(openUntil)) {
                return CircuitBreakerState.OPEN;
            }
            return CircuitBreakerState.HALF_OPEN;
        }

        synchronized boolean recordTransientFailure(
                Instant now,
                int failureThreshold,
                java.time.Duration openDuration
        ) {
            if (openUntil != null && !now.isBefore(openUntil)) {
                // Half-open probe failed: re-open immediately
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
