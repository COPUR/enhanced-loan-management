package com.loanmanagement.runtime.repayment.audittrail;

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
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Single-domain BIAN loan repayment schedule reconciliation audit trail guard service (ELMS-200).
 *
 * <p>Enforces fail-closed pre-flight policy, optimistic locking, and balance conservation guards
 * prior to ledger mutation; records tamper-evident SHA-256 hash-chained before/after principal-interest
 * balance snapshots and schedule digests; supports retention-locked cryptographic checkpoint sealing;
 * and emits atomic transactional outbox events within one {@code @Transactional} boundary.
 */
public class RepaymentReconciliationAuditTrailGuardService {

    private static final int MONEY_SCALE = 2;
    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);

    private final RepaymentReconciliationAuditTrailService auditService;
    private final RepaymentAuditStore auditStore;
    private final RepaymentAuditTrailStore trailStore;
    private final RepaymentAuditTrailPolicy policy;
    private final Clock clock;

    public RepaymentReconciliationAuditTrailGuardService(
            RepaymentReconciliationAuditTrailService auditService,
            RepaymentAuditStore auditStore,
            RepaymentAuditTrailStore trailStore,
            RepaymentAuditTrailPolicy policy,
            Clock clock
    ) {
        this.auditService = Objects.requireNonNull(auditService, "auditService must not be null");
        this.auditStore = Objects.requireNonNull(auditStore, "auditStore must not be null");
        this.trailStore = Objects.requireNonNull(trailStore, "trailStore must not be null");
        this.policy = Objects.requireNonNull(policy, "policy must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional(rollbackFor = Exception.class)
    public RepaymentAuditTrailOutcome executeAndRecordAuditTrail(RepaymentAuditRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        validateRequestAgainstPolicy(request);

        RepaymentAuditLedgerState beforeLoan = loadTenantLoanOrFail(request.tenantId(), request.loanId());
        String fingerprint = payloadFingerprint(request);

        Optional<StoredRepaymentAuditIdempotency> existingIdem =
                auditStore.findIdempotency(request.tenantId(), request.idempotencyKey());
        if (existingIdem.isPresent()) {
            if (!existingIdem.get().payloadFingerprint().equals(fingerprint)) {
                throw new RepaymentAuditConflictException(
                        "Idempotency key reused with conflicting payload: " + request.idempotencyKey()
                );
            }
        } else {
            runPreFlightGuards(beforeLoan, request);
        }

        BigDecimal remainingPrincipalBefore = scale(beforeLoan.remainingPrincipal());
        BigDecimal remainingInterestBefore = scale(beforeLoan.remainingInterestTotal());
        String scheduleDigestBefore = computeScheduleDigest(beforeLoan.installments());
        long ledgerVersionBefore = beforeLoan.version();

        RepaymentAuditReceipt receipt = auditService.recordAndApplyRepayment(request);
        RepaymentAuditLedgerState afterLoan = loadTenantLoanOrFail(request.tenantId(), request.loanId());

        BigDecimal remainingPrincipalAfter = scale(afterLoan.remainingPrincipal());
        BigDecimal remainingInterestAfter = scale(afterLoan.remainingInterestTotal());
        String scheduleDigestAfter = computeScheduleDigest(afterLoan.installments());
        long ledgerVersionAfter = afterLoan.version();

        RepaymentAuditTrailTransitionType transitionType;
        BigDecimal principalApplied;
        BigDecimal interestApplied;
        if (receipt.replayed()) {
            transitionType = RepaymentAuditTrailTransitionType.REPAYMENT_REPLAY_ATTESTED;
            principalApplied = ZERO;
            interestApplied = ZERO;
        } else if (receipt.loanStatusAfter() == RepaymentLedgerStatus.PAID_OFF) {
            transitionType = RepaymentAuditTrailTransitionType.REPAYMENT_PAYOFF_SETTLED;
            principalApplied = scale(receipt.principalApplied());
            interestApplied = scale(receipt.interestApplied());
        } else {
            transitionType = RepaymentAuditTrailTransitionType.REPAYMENT_ALLOCATED;
            principalApplied = scale(receipt.principalApplied());
            interestApplied = scale(receipt.interestApplied());
        }

        List<RepaymentAuditTrailRecord> existingRecords =
                trailStore.findTrailRecords(request.tenantId(), request.loanId());
        long nextSeq = existingRecords.isEmpty()
                ? 1L
                : existingRecords.get(existingRecords.size() - 1).trailSequence() + 1L;
        String previousHash = existingRecords.isEmpty()
                ? RepaymentAuditTrailRecord.GENESIS_HASH
                : existingRecords.get(existingRecords.size() - 1).recordHash();

        Instant now = Instant.now(clock);
        String recordHash = RepaymentAuditTrailRecord.computeRecordHash(
                request.tenantId(),
                request.loanId(),
                nextSeq,
                transitionType,
                request.idempotencyKey(),
                fingerprint,
                scale(receipt.paymentAmount()),
                principalApplied,
                interestApplied,
                remainingPrincipalBefore,
                remainingPrincipalAfter,
                remainingInterestBefore,
                remainingInterestAfter,
                scheduleDigestBefore,
                scheduleDigestAfter,
                ledgerVersionBefore,
                ledgerVersionAfter,
                request.currency(),
                request.actorRole(),
                request.correlationId(),
                previousHash,
                now
        );

        RepaymentAuditTrailRecord trailRecord = new RepaymentAuditTrailRecord(
                UUID.randomUUID(),
                request.tenantId(),
                request.loanId(),
                nextSeq,
                transitionType,
                request.idempotencyKey(),
                fingerprint,
                scale(receipt.paymentAmount()),
                principalApplied,
                interestApplied,
                remainingPrincipalBefore,
                remainingPrincipalAfter,
                remainingInterestBefore,
                remainingInterestAfter,
                scheduleDigestBefore,
                scheduleDigestAfter,
                ledgerVersionBefore,
                ledgerVersionAfter,
                request.currency(),
                request.actorRole(),
                request.correlationId(),
                previousHash,
                recordHash,
                now
        );

        RepaymentAuditTrailOutboxEvent outboxEvent = buildTrailOutboxEvent(trailRecord, receipt.repaymentId(), now);
        trailStore.appendTrailRecordAtomically(trailRecord, outboxEvent);

        return new RepaymentAuditTrailOutcome(
                request.tenantId(),
                request.loanId(),
                receipt.replayed(),
                receipt,
                trailRecord,
                outboxEvent
        );
    }

    @Transactional(rollbackFor = Exception.class)
    public RepaymentAuditCheckpoint sealAuditCheckpoint(
            UUID tenantId,
            UUID loanId,
            String actorRole,
            String correlationId
    ) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        if (!policy.isActorRoleAllowed(actorRole)) {
            throw new SecurityException("Actor role not permitted: " + actorRole);
        }
        if (correlationId == null || correlationId.isBlank()
                || correlationId.length() > policy.maxCorrelationIdLength()) {
            throw new IllegalArgumentException("correlationId is blank or exceeds policy limit");
        }

        RepaymentAuditLedgerState loan = loadTenantLoanOrFail(tenantId, loanId);
        List<RepaymentAuditTrailRecord> records = trailStore.findTrailRecords(tenantId, loanId);
        List<RepaymentAuditCheckpoint> existingCheckpoints = trailStore.findCheckpoints(tenantId, loanId);

        long fromSequence = existingCheckpoints.isEmpty()
                ? 1L
                : existingCheckpoints.get(existingCheckpoints.size() - 1).toSequence() + 1L;

        List<RepaymentAuditTrailRecord> unsealedSlice = records.stream()
                .filter(r -> r.trailSequence() >= fromSequence)
                .toList();

        boolean hasUnsealedBusinessTransition = unsealedSlice.stream()
                .anyMatch(r -> r.transitionType() != RepaymentAuditTrailTransitionType.CHECKPOINT_SEALED);
        if (!hasUnsealedBusinessTransition) {
            throw new IllegalStateException(
                    "No unsealed audit trail transitions available to seal for loan " + loanId
            );
        }

        RepaymentAuditTrailVerificationReport preCheck = verifyComplianceAuditTrail(tenantId, loanId);
        if (!preCheck.fullyVerified()) {
            throw new RepaymentAuditTrailIntegrityException(
                    "AUDIT_TRAIL_INTEGRITY_VIOLATION",
                    "Cannot seal checkpoint on unverified audit trail: " + preCheck.failureReason()
            );
        }

        long toSequence = records.get(records.size() - 1).trailSequence();
        long checkpointNumber = existingCheckpoints.size() + 1L;
        List<String> sliceHashes = unsealedSlice.stream()
                .map(RepaymentAuditTrailRecord::recordHash)
                .toList();

        String rootHash = RepaymentAuditCheckpoint.computeCheckpointRootHash(
                tenantId,
                loanId,
                checkpointNumber,
                fromSequence,
                toSequence,
                sliceHashes
        );

        Instant now = Instant.now(clock);
        Instant retentionLockedUntil = now.plus(Duration.ofDays(policy.retentionDays()));
        BigDecimal remainingPrincipal = scale(loan.remainingPrincipal());
        BigDecimal remainingInterest = scale(loan.remainingInterestTotal());
        String scheduleDigest = computeScheduleDigest(loan.installments());

        RepaymentAuditCheckpoint checkpoint = new RepaymentAuditCheckpoint(
                UUID.randomUUID(),
                tenantId,
                loanId,
                checkpointNumber,
                fromSequence,
                toSequence,
                rootHash,
                scale(loan.totalPrincipalPaid()),
                scale(loan.totalInterestPaid()),
                remainingPrincipal,
                remainingInterest,
                actorRole.trim(),
                correlationId.trim(),
                now,
                retentionLockedUntil
        );

        long sealSequence = toSequence + 1L;
        String previousHash = records.get(records.size() - 1).recordHash();
        String sealKey = "checkpoint-" + checkpointNumber;
        String sealRecordHash = RepaymentAuditTrailRecord.computeRecordHash(
                tenantId,
                loanId,
                sealSequence,
                RepaymentAuditTrailTransitionType.CHECKPOINT_SEALED,
                sealKey,
                rootHash,
                ZERO,
                ZERO,
                ZERO,
                remainingPrincipal,
                remainingPrincipal,
                remainingInterest,
                remainingInterest,
                scheduleDigest,
                scheduleDigest,
                loan.version(),
                loan.version(),
                loan.currency(),
                actorRole.trim(),
                correlationId.trim(),
                previousHash,
                now
        );

        RepaymentAuditTrailRecord sealRecord = new RepaymentAuditTrailRecord(
                UUID.randomUUID(),
                tenantId,
                loanId,
                sealSequence,
                RepaymentAuditTrailTransitionType.CHECKPOINT_SEALED,
                sealKey,
                rootHash,
                ZERO,
                ZERO,
                ZERO,
                remainingPrincipal,
                remainingPrincipal,
                remainingInterest,
                remainingInterest,
                scheduleDigest,
                scheduleDigest,
                loan.version(),
                loan.version(),
                loan.currency(),
                actorRole.trim(),
                correlationId.trim(),
                previousHash,
                sealRecordHash,
                now
        );

        RepaymentAuditTrailOutboxEvent outboxEvent = buildCheckpointOutboxEvent(checkpoint, sealRecord, now);
        trailStore.sealCheckpointAtomically(checkpoint, sealRecord, outboxEvent);
        return checkpoint;
    }

    @Transactional(readOnly = true)
    public RepaymentAuditTrailVerificationReport verifyComplianceAuditTrail(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");

        RepaymentAuditLedgerState loan = loadTenantLoanOrFail(tenantId, loanId);
        List<RepaymentAuditTrailRecord> records = trailStore.findTrailRecords(tenantId, loanId);
        List<RepaymentAuditCheckpoint> checkpoints = trailStore.findCheckpoints(tenantId, loanId);

        boolean chainIntact = true;
        boolean snapshotContinuityIntact = true;
        boolean checkpointsIntact = true;
        String failureReason = "";

        BigDecimal auditedPrincipalPaid = ZERO;
        BigDecimal auditedInterestPaid = ZERO;
        String expectedPreviousHash = RepaymentAuditTrailRecord.GENESIS_HASH;
        long expectedSequence = 1L;
        RepaymentAuditTrailRecord previousRecord = null;

        for (RepaymentAuditTrailRecord record : records) {
            if (record.trailSequence() != expectedSequence) {
                chainIntact = false;
                failureReason = "sequence gap at expected=" + expectedSequence + " actual=" + record.trailSequence();
                break;
            }
            if (!expectedPreviousHash.equals(record.previousHash())) {
                chainIntact = false;
                failureReason = "previousHash mismatch at seq=" + expectedSequence;
                break;
            }
            String recomputed = RepaymentAuditTrailRecord.computeRecordHash(
                    record.tenantId(),
                    record.loanId(),
                    record.trailSequence(),
                    record.transitionType(),
                    record.idempotencyKey(),
                    record.payloadFingerprint(),
                    record.paymentAmount(),
                    record.principalApplied(),
                    record.interestApplied(),
                    record.remainingPrincipalBefore(),
                    record.remainingPrincipalAfter(),
                    record.remainingInterestBefore(),
                    record.remainingInterestAfter(),
                    record.scheduleDigestBefore(),
                    record.scheduleDigestAfter(),
                    record.ledgerVersionBefore(),
                    record.ledgerVersionAfter(),
                    record.currency(),
                    record.actorRole(),
                    record.correlationId(),
                    record.previousHash(),
                    record.recordedAt()
            );
            if (!recomputed.equals(record.recordHash())) {
                chainIntact = false;
                failureReason = "record hash mismatch at seq=" + expectedSequence;
                break;
            }

            if (previousRecord != null) {
                boolean principalLink = previousRecord.remainingPrincipalAfter()
                        .compareTo(record.remainingPrincipalBefore()) == 0;
                boolean interestLink = previousRecord.remainingInterestAfter()
                        .compareTo(record.remainingInterestBefore()) == 0;
                boolean digestLink = previousRecord.scheduleDigestAfter().equals(record.scheduleDigestBefore());
                if (!principalLink || !interestLink || !digestLink) {
                    snapshotContinuityIntact = false;
                    if (failureReason.isEmpty()) {
                        failureReason = "snapshot continuity break at seq=" + expectedSequence;
                    }
                }
            }

            if (record.transitionType() == RepaymentAuditTrailTransitionType.REPAYMENT_ALLOCATED
                    || record.transitionType() == RepaymentAuditTrailTransitionType.REPAYMENT_PAYOFF_SETTLED) {
                BigDecimal splitSum = scale(record.principalApplied().add(record.interestApplied()));
                BigDecimal expectedPrincipalAfter =
                        scale(record.remainingPrincipalBefore().subtract(record.principalApplied()));
                BigDecimal expectedInterestAfter =
                        scale(record.remainingInterestBefore().subtract(record.interestApplied()));
                if (splitSum.compareTo(record.paymentAmount()) != 0
                        || expectedPrincipalAfter.compareTo(record.remainingPrincipalAfter()) != 0
                        || expectedInterestAfter.compareTo(record.remainingInterestAfter()) != 0) {
                    snapshotContinuityIntact = false;
                    if (failureReason.isEmpty()) {
                        failureReason = "balance arithmetic conservation violation at seq=" + expectedSequence;
                    }
                }
                auditedPrincipalPaid = scale(auditedPrincipalPaid.add(record.principalApplied()));
                auditedInterestPaid = scale(auditedInterestPaid.add(record.interestApplied()));
            } else {
                if (record.principalApplied().signum() != 0
                        || record.interestApplied().signum() != 0
                        || record.remainingPrincipalBefore().compareTo(record.remainingPrincipalAfter()) != 0
                        || record.remainingInterestBefore().compareTo(record.remainingInterestAfter()) != 0
                        || !record.scheduleDigestBefore().equals(record.scheduleDigestAfter())) {
                    snapshotContinuityIntact = false;
                    if (failureReason.isEmpty()) {
                        failureReason = "non-mutating transition altered balance snapshot at seq=" + expectedSequence;
                    }
                }
            }

            expectedPreviousHash = record.recordHash();
            expectedSequence += 1L;
            previousRecord = record;
        }

        long sealedUpToSequence = 0L;
        long expectedCheckpointNum = 1L;
        for (RepaymentAuditCheckpoint cp : checkpoints) {
            if (cp.checkpointNumber() != expectedCheckpointNum) {
                checkpointsIntact = false;
                if (failureReason.isEmpty()) {
                    failureReason = "checkpoint sequence gap at expected=" + expectedCheckpointNum;
                }
                break;
            }
            if (cp.fromSequence() != sealedUpToSequence + 1L || cp.toSequence() > records.size()) {
                checkpointsIntact = false;
                if (failureReason.isEmpty()) {
                    failureReason = "checkpoint range discontinuity at checkpoint=" + cp.checkpointNumber();
                }
                break;
            }
            List<String> sliceHashes = records.subList((int) (cp.fromSequence() - 1L), (int) cp.toSequence()).stream()
                    .map(RepaymentAuditTrailRecord::recordHash)
                    .toList();
            String expectedRoot = RepaymentAuditCheckpoint.computeCheckpointRootHash(
                    cp.tenantId(),
                    cp.loanId(),
                    cp.checkpointNumber(),
                    cp.fromSequence(),
                    cp.toSequence(),
                    sliceHashes
            );
            if (!expectedRoot.equals(cp.checkpointRootHash())) {
                checkpointsIntact = false;
                if (failureReason.isEmpty()) {
                    failureReason = "checkpoint root hash mismatch at checkpoint=" + cp.checkpointNumber();
                }
                break;
            }
            sealedUpToSequence = cp.toSequence();
            expectedCheckpointNum += 1L;
        }

        RepaymentAuditVerificationReport underlyingReport = auditService.verifyAuditTrailAndReconcile(tenantId, loanId);
        boolean scheduleBalanced = underlyingReport.scheduleBalanced();
        BigDecimal principalVariance = scale(loan.totalPrincipalPaid().subtract(auditedPrincipalPaid).abs());
        BigDecimal interestVariance = scale(loan.totalInterestPaid().subtract(auditedInterestPaid).abs());

        if (previousRecord != null) {
            String liveDigest = computeScheduleDigest(loan.installments());
            if (previousRecord.remainingPrincipalAfter().compareTo(loan.remainingPrincipal()) != 0
                    || previousRecord.remainingInterestAfter().compareTo(loan.remainingInterestTotal()) != 0
                    || !previousRecord.scheduleDigestAfter().equals(liveDigest)) {
                snapshotContinuityIntact = false;
                if (failureReason.isEmpty()) {
                    failureReason = "latest trail snapshot diverged from live loan ledger";
                }
            }
        }

        boolean ledgerReconciled = underlyingReport.reconciled()
                && principalVariance.signum() == 0
                && interestVariance.signum() == 0;
        if (!ledgerReconciled && failureReason.isEmpty()) {
            failureReason = underlyingReport.brokenReason().isEmpty()
                    ? "principal or interest variance detected"
                    : underlyingReport.brokenReason();
        }

        return new RepaymentAuditTrailVerificationReport(
                tenantId,
                loanId,
                records.size(),
                checkpoints.size(),
                sealedUpToSequence,
                chainIntact,
                snapshotContinuityIntact,
                checkpointsIntact,
                scheduleBalanced,
                ledgerReconciled,
                principalVariance,
                interestVariance,
                failureReason
        );
    }

    @Transactional(readOnly = true)
    public List<RepaymentAuditTrailRecord> findAuditTrail(UUID tenantId, UUID loanId) {
        loadTenantLoanOrFail(tenantId, loanId);
        return trailStore.findTrailRecords(tenantId, loanId);
    }

    @Transactional(readOnly = true)
    public List<RepaymentAuditCheckpoint> findCheckpoints(UUID tenantId, UUID loanId) {
        loadTenantLoanOrFail(tenantId, loanId);
        return trailStore.findCheckpoints(tenantId, loanId);
    }

    public static String computeScheduleDigest(List<RepaymentScheduleInstallment> installments) {
        Objects.requireNonNull(installments, "installments must not be null");
        StringBuilder sb = new StringBuilder("SCHEDULE_V1");
        installments.stream()
                .sorted(Comparator.comparingInt(RepaymentScheduleInstallment::installmentNumber))
                .forEach(inst -> sb.append('|')
                        .append(inst.installmentNumber()).append(':')
                        .append(scale(inst.scheduledPrincipal()).toPlainString()).append('/')
                        .append(scale(inst.scheduledInterest()).toPlainString()).append('/')
                        .append(scale(inst.paidPrincipal()).toPlainString()).append('/')
                        .append(scale(inst.paidInterest()).toPlainString()));
        return RepaymentAuditTrailRecord.sha256Hex(sb.toString());
    }

    private void validateRequestAgainstPolicy(RepaymentAuditRequest request) {
        if (request.idempotencyKey().length() > policy.maxIdempotencyKeyLength()) {
            throw new IllegalArgumentException("idempotencyKey exceeds maximum policy length");
        }
        if (request.correlationId().length() > policy.maxCorrelationIdLength()) {
            throw new IllegalArgumentException("correlationId exceeds maximum policy length");
        }
        if (!policy.isActorRoleAllowed(request.actorRole())) {
            throw new SecurityException("Actor role not permitted: " + request.actorRole());
        }
    }

    private void runPreFlightGuards(RepaymentAuditLedgerState loan, RepaymentAuditRequest request) {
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
        if (request.expectedVersion() != loan.version()) {
            throw new OptimisticLockingFailureException(
                    "Stale loan version: expected=" + request.expectedVersion() + " actual=" + loan.version()
            );
        }
        Optional<String> drift = checkScheduleBalanceInvariants(loan);
        if (drift.isPresent()) {
            throw new RepaymentBalanceDriftException("PRE_REPAYMENT_BALANCE_DRIFT", drift.get());
        }
        BigDecimal payment = scale(request.paymentAmount());
        BigDecimal payoffRemaining = scale(loan.totalPayoffRemaining());
        if (payment.compareTo(payoffRemaining) > 0) {
            throw new RepaymentBalanceDriftException(
                    "OVERPAYMENT_EXCEEDS_PAYOFF",
                    "Payment " + payment + " exceeds remaining payoff " + payoffRemaining
            );
        }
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
        BigDecimal conserved = scale(loan.remainingPrincipal().add(loan.totalPrincipalPaid()));
        if (conserved.compareTo(loan.originalPrincipal()) != 0) {
            return Optional.of("principal conservation violated: remaining+paid="
                    + conserved + " != original=" + loan.originalPrincipal());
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
            return Optional.of("schedule scheduledPrincipal sum mismatch");
        }
        if (sumScheduledInterest.compareTo(loan.totalInterestAccrued()) != 0) {
            return Optional.of("schedule scheduledInterest sum mismatch");
        }
        if (sumPaidPrincipal.compareTo(loan.totalPrincipalPaid()) != 0) {
            return Optional.of("schedule paidPrincipal sum mismatch");
        }
        if (sumPaidInterest.compareTo(loan.totalInterestPaid()) != 0) {
            return Optional.of("schedule paidInterest sum mismatch");
        }
        if (sumRemainingPrincipal.compareTo(loan.remainingPrincipal()) != 0) {
            return Optional.of("schedule remainingPrincipal sum mismatch");
        }
        return Optional.empty();
    }

    private RepaymentAuditLedgerState loadTenantLoanOrFail(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Optional<RepaymentAuditLedgerState> optionalLoan = auditStore.findLoan(tenantId, loanId);
        if (optionalLoan.isEmpty()) {
            if (auditStore.existsLoanInAnyTenant(loanId) || trailStore.existsTrailInAnyTenant(loanId)) {
                throw new SecurityException("Cross-tenant access denied for loan " + loanId);
            }
            throw new IllegalArgumentException("Loan not found: " + loanId);
        }
        return optionalLoan.get();
    }

    private static RepaymentAuditTrailOutboxEvent buildTrailOutboxEvent(
            RepaymentAuditTrailRecord record,
            UUID repaymentId,
            Instant now
    ) {
        String payloadJson = String.format(
                "{\"recordId\":\"%s\",\"repaymentId\":\"%s\",\"tenantId\":\"%s\",\"loanId\":\"%s\","
                        + "\"trailSequence\":%d,\"transitionType\":\"%s\",\"idempotencyKey\":\"%s\","
                        + "\"paymentAmount\":\"%s\",\"principalApplied\":\"%s\",\"interestApplied\":\"%s\","
                        + "\"remainingPrincipalBefore\":\"%s\",\"remainingPrincipalAfter\":\"%s\","
                        + "\"remainingInterestBefore\":\"%s\",\"remainingInterestAfter\":\"%s\","
                        + "\"ledgerVersionBefore\":%d,\"ledgerVersionAfter\":%d,"
                        + "\"currency\":\"%s\",\"recordHash\":\"%s\"}",
                record.recordId(),
                repaymentId,
                record.tenantId(),
                record.loanId(),
                record.trailSequence(),
                record.transitionType().name(),
                record.idempotencyKey(),
                scale(record.paymentAmount()).toPlainString(),
                scale(record.principalApplied()).toPlainString(),
                scale(record.interestApplied()).toPlainString(),
                scale(record.remainingPrincipalBefore()).toPlainString(),
                scale(record.remainingPrincipalAfter()).toPlainString(),
                scale(record.remainingInterestBefore()).toPlainString(),
                scale(record.remainingInterestAfter()).toPlainString(),
                record.ledgerVersionBefore(),
                record.ledgerVersionAfter(),
                record.currency(),
                record.recordHash()
        );
        return new RepaymentAuditTrailOutboxEvent(
                UUID.randomUUID(),
                record.tenantId(),
                record.loanId(),
                RepaymentAuditTrailOutboxEvent.EVENT_TYPE,
                payloadJson,
                now
        );
    }

    private static RepaymentAuditTrailOutboxEvent buildCheckpointOutboxEvent(
            RepaymentAuditCheckpoint checkpoint,
            RepaymentAuditTrailRecord sealRecord,
            Instant now
    ) {
        String payloadJson = String.format(
                "{\"checkpointId\":\"%s\",\"recordId\":\"%s\",\"tenantId\":\"%s\",\"loanId\":\"%s\","
                        + "\"checkpointNumber\":%d,\"fromSequence\":%d,\"toSequence\":%d,"
                        + "\"checkpointRootHash\":\"%s\",\"remainingPrincipal\":\"%s\",\"remainingInterest\":\"%s\","
                        + "\"retentionLockedUntil\":\"%s\",\"recordHash\":\"%s\"}",
                checkpoint.checkpointId(),
                sealRecord.recordId(),
                checkpoint.tenantId(),
                checkpoint.loanId(),
                checkpoint.checkpointNumber(),
                checkpoint.fromSequence(),
                checkpoint.toSequence(),
                checkpoint.checkpointRootHash(),
                scale(checkpoint.remainingPrincipal()).toPlainString(),
                scale(checkpoint.remainingInterest()).toPlainString(),
                checkpoint.retentionLockedUntil().toString(),
                sealRecord.recordHash()
        );
        return new RepaymentAuditTrailOutboxEvent(
                UUID.randomUUID(),
                checkpoint.tenantId(),
                checkpoint.loanId(),
                RepaymentAuditTrailOutboxEvent.EVENT_TYPE,
                payloadJson,
                now
        );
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
        return RepaymentAuditTrailRecord.sha256Hex(canonical);
    }

    private static BigDecimal scale(BigDecimal value) {
        return value.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);
    }
}
