package com.loanmanagement.runtime.disbursement.audit;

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

/**
 * Single-domain BIAN loan disbursement audit trail service enforcing tenant-scoped idempotency,
 * exact BigDecimal reconciliation, optimistic locking, tamper-evident SHA-256 hash chaining,
 * and atomic transactional outbox emission.
 */
public class DisbursementAuditTrailService {

    private static final int MONEY_SCALE = 2;
    private static final BigDecimal ZERO = BigDecimal.ZERO.setScale(MONEY_SCALE, RoundingMode.HALF_EVEN);

    private final DisbursementAuditStore store;
    private final Clock clock;

    public DisbursementAuditTrailService(DisbursementAuditStore store, Clock clock) {
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional
    public DisbursementAuditReceipt recordAndExecuteDisbursement(DisbursementAuditRequest request) {
        Objects.requireNonNull(request, "request must not be null");

        String fingerprint = payloadFingerprint(request);
        Optional<StoredAuditIdempotency> existingIdem =
                store.findIdempotency(request.tenantId(), request.idempotencyKey());
        if (existingIdem.isPresent()) {
            StoredAuditIdempotency stored = existingIdem.get();
            if (!stored.payloadFingerprint().equals(fingerprint)) {
                throw new DisbursementAuditConflictException(
                        "Idempotency key reused with conflicting payload: " + request.idempotencyKey()
                );
            }
            DisbursementAuditLedgerState currentLoan = loadTenantLoanOrFail(request.tenantId(), request.loanId());
            Instant now = Instant.now(clock);
            long nextSeq = currentLoan.lastAuditSequence() + 1L;
            long nextVersion = currentLoan.version() + 1L;
            BigDecimal normalizedAmount = scale(request.principalAmount());
            String entryHash = DisbursementAuditEntry.computeEntryHash(
                    request.tenantId(),
                    request.loanId(),
                    nextSeq,
                    AuditTransitionType.DISBURSEMENT_REPLAYED,
                    AuditOutcomeStatus.REPLAYED,
                    request.idempotencyKey(),
                    fingerprint,
                    normalizedAmount,
                    request.currency(),
                    request.actorRole(),
                    request.correlationId(),
                    currentLoan.lastAuditHash(),
                    now
            );
            DisbursementAuditEntry replayEntry = new DisbursementAuditEntry(
                    UUID.randomUUID(),
                    request.tenantId(),
                    request.loanId(),
                    nextSeq,
                    AuditTransitionType.DISBURSEMENT_REPLAYED,
                    AuditOutcomeStatus.REPLAYED,
                    request.idempotencyKey(),
                    fingerprint,
                    normalizedAmount,
                    request.currency(),
                    request.actorRole(),
                    request.correlationId(),
                    currentLoan.lastAuditHash(),
                    entryHash,
                    now
            );
            DisbursementAuditOutboxEvent replayOutbox = buildOutboxEvent(
                    stored.originalReceipt().disbursementId(),
                    replayEntry,
                    nextVersion,
                    now
            );
            DisbursementAuditLedgerState updatedState = new DisbursementAuditLedgerState(
                    currentLoan.tenantId(),
                    currentLoan.loanId(),
                    scale(currentLoan.approvedPrincipal()),
                    currentLoan.currency(),
                    true,
                    nextVersion,
                    nextSeq,
                    entryHash
            );
            store.commitAuditedTransitionAtomically(
                    updatedState,
                    currentLoan.version(),
                    null,
                    replayEntry,
                    replayOutbox
            );
            return stored.originalReceipt().asReplayed(nextVersion, replayEntry, replayOutbox);
        }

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

        Instant now = Instant.now(clock);
        UUID disbursementId = UUID.randomUUID();
        long nextSeq = loan.lastAuditSequence() + 1L;
        long nextVersion = loan.version() + 1L;

        String entryHash = DisbursementAuditEntry.computeEntryHash(
                request.tenantId(),
                request.loanId(),
                nextSeq,
                AuditTransitionType.DISBURSEMENT_EXECUTED,
                AuditOutcomeStatus.ACCEPTED,
                request.idempotencyKey(),
                fingerprint,
                normalizedAmount,
                request.currency(),
                request.actorRole(),
                request.correlationId(),
                loan.lastAuditHash(),
                now
        );

        DisbursementAuditEntry auditEntry = new DisbursementAuditEntry(
                UUID.randomUUID(),
                request.tenantId(),
                request.loanId(),
                nextSeq,
                AuditTransitionType.DISBURSEMENT_EXECUTED,
                AuditOutcomeStatus.ACCEPTED,
                request.idempotencyKey(),
                fingerprint,
                normalizedAmount,
                request.currency(),
                request.actorRole(),
                request.correlationId(),
                loan.lastAuditHash(),
                entryHash,
                now
        );

        DisbursementAuditOutboxEvent outboxEvent = buildOutboxEvent(disbursementId, auditEntry, nextVersion, now);

        DisbursementAuditLedgerState updatedState = new DisbursementAuditLedgerState(
                loan.tenantId(),
                loan.loanId(),
                approvedAmount,
                loan.currency(),
                true,
                nextVersion,
                nextSeq,
                entryHash
        );

        DisbursementAuditReceipt receipt = new DisbursementAuditReceipt(
                disbursementId,
                request.tenantId(),
                request.loanId(),
                request.idempotencyKey(),
                normalizedAmount,
                request.currency(),
                nextVersion,
                false,
                auditEntry,
                outboxEvent
        );

        store.commitAuditedTransitionAtomically(
                updatedState,
                request.expectedVersion(),
                new StoredAuditIdempotency(request.idempotencyKey(), fingerprint, receipt),
                auditEntry,
                outboxEvent
        );

        return receipt;
    }

    @Transactional(readOnly = true)
    public AuditChainVerificationReport verifyAuditTrailAndReconcile(UUID tenantId, UUID loanId) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");

        DisbursementAuditLedgerState loan = loadTenantLoanOrFail(tenantId, loanId);
        List<DisbursementAuditEntry> entries = store.findAuditTrail(tenantId, loanId);

        BigDecimal expectedPrincipal = scale(loan.approvedPrincipal());
        BigDecimal auditedDisbursedPrincipal = ZERO;
        boolean chainIntact = true;
        String brokenReason = "";
        String expectedPrevHash = DisbursementAuditEntry.GENESIS_HASH;
        long expectedSeq = 1L;

        for (DisbursementAuditEntry entry : entries) {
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
            String recomputed = DisbursementAuditEntry.computeEntryHash(
                    entry.tenantId(),
                    entry.loanId(),
                    entry.sequenceNumber(),
                    entry.transitionType(),
                    entry.outcome(),
                    entry.idempotencyKey(),
                    entry.payloadFingerprint(),
                    entry.principalAmount(),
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
            if (entry.transitionType() == AuditTransitionType.DISBURSEMENT_EXECUTED
                    && entry.outcome() == AuditOutcomeStatus.ACCEPTED) {
                auditedDisbursedPrincipal = auditedDisbursedPrincipal.add(scale(entry.principalAmount()));
            }
            expectedPrevHash = entry.entryHash();
            expectedSeq += 1L;
        }

        BigDecimal variance = expectedPrincipal.subtract(auditedDisbursedPrincipal).abs();
        boolean reconciled = chainIntact
                && loan.disbursed()
                && !entries.isEmpty()
                && variance.compareTo(ZERO) == 0;

        return new AuditChainVerificationReport(
                tenantId,
                loanId,
                entries.size(),
                chainIntact,
                reconciled,
                expectedPrincipal,
                auditedDisbursedPrincipal,
                variance,
                brokenReason
        );
    }

    private DisbursementAuditLedgerState loadTenantLoanOrFail(UUID tenantId, UUID loanId) {
        Optional<DisbursementAuditLedgerState> optionalLoan = store.findLoan(tenantId, loanId);
        if (optionalLoan.isEmpty()) {
            if (store.existsLoanInAnyTenant(loanId)) {
                throw new SecurityException("Cross-tenant access denied for loan " + loanId);
            }
            throw new IllegalArgumentException("Loan not found: " + loanId);
        }
        return optionalLoan.get();
    }

    private static DisbursementAuditOutboxEvent buildOutboxEvent(
            UUID disbursementId,
            DisbursementAuditEntry entry,
            long version,
            Instant now
    ) {
        String payloadJson = String.format(
                "{\"disbursementId\":\"%s\",\"auditEntryId\":\"%s\",\"tenantId\":\"%s\",\"loanId\":\"%s\",\"sequenceNumber\":%d,\"transitionType\":\"%s\",\"outcome\":\"%s\",\"idempotencyKey\":\"%s\",\"principalAmount\":\"%s\",\"currency\":\"%s\",\"entryHash\":\"%s\",\"version\":%d}",
                disbursementId,
                entry.auditEntryId(),
                entry.tenantId(),
                entry.loanId(),
                entry.sequenceNumber(),
                entry.transitionType().name(),
                entry.outcome().name(),
                entry.idempotencyKey(),
                scale(entry.principalAmount()).toPlainString(),
                entry.currency(),
                entry.entryHash(),
                version
        );
        return new DisbursementAuditOutboxEvent(
                UUID.randomUUID(),
                entry.tenantId(),
                entry.loanId(),
                DisbursementAuditOutboxEvent.EVENT_TYPE,
                payloadJson,
                now
        );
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
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }
}
