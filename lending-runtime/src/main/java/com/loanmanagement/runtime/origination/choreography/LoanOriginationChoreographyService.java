package com.loanmanagement.runtime.origination.choreography;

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
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Single-domain BIAN Loan Origination, Underwriting, Disbursement, and Servicing Choreography service.
 * Enforces explicit state transitions, exact BigDecimal monetary arithmetic, optimistic locking,
 * fail-closed validation, idempotent replay with payload-fingerprint conflict checks,
 * SHA-256 hash-chained audit entries, and atomic transactional outbox emission.
 */
public class LoanOriginationChoreographyService {

    private static final String SCOPE_INITIATE = "INITIATE";
    private static final String SCOPE_UNDERWRITE = "EVALUATE_UNDERWRITING";
    private static final String SCOPE_DISBURSE = "EXECUTE_DISBURSEMENT";
    private static final String SCOPE_SERVICING = "ACTIVATE_SERVICING";
    private static final String SCOPE_COMPENSATE = "COMPENSATE";

    private final LoanChoreographyStore store;
    private final OriginationChoreographyPolicy policy;
    private final Clock clock;

    public LoanOriginationChoreographyService(
            LoanChoreographyStore store,
            OriginationChoreographyPolicy policy,
            Clock clock
    ) {
        this.store = Objects.requireNonNull(store, "store must not be null");
        this.policy = Objects.requireNonNull(policy, "policy must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional(rollbackFor = Exception.class)
    public LoanChoreographyReceipt initiateOrigination(LoanOriginationCommand command) {
        validateOriginationCommand(command);

        BigDecimal principal = command.principalAmount().setScale(2, RoundingMode.HALF_EVEN);
        BigDecimal monthlyIncome = command.monthlyIncome().setScale(2, RoundingMode.HALF_EVEN);
        BigDecimal existingDebt = command.existingMonthlyDebt().setScale(2, RoundingMode.HALF_EVEN);
        String currency = command.currency().trim().toUpperCase();
        String fingerprint = sha256(
                "INIT|" + command.tenantId() + "|" + command.customerId() + "|"
                        + principal.toPlainString() + "|" + currency + "|"
                        + command.termMonths() + "|" + command.creditScore() + "|"
                        + monthlyIncome.toPlainString() + "|" + existingDebt.toPlainString()
        );

        Optional<LoanChoreographyReceipt> replayed = checkIdempotentReplay(
                command.tenantId(), SCOPE_INITIATE, command.idempotencyKey(), fingerprint
        );
        if (replayed.isPresent()) {
            return replayed.get();
        }

        BigDecimal dti = existingDebt.divide(monthlyIncome, 4, RoundingMode.HALF_EVEN);
        BigDecimal totalRepayment = computeTotalScheduledRepayment(principal, command.termMonths());
        Instant now = clock.instant();
        UUID choreographyId = UUID.randomUUID();

        LoanChoreographyTransitionEntry entry = buildTransitionEntry(
                command.tenantId(),
                choreographyId,
                1L,
                LoanChoreographyAction.INITIATE,
                null,
                LoanChoreographyStatus.INITIATED,
                command.idempotencyKey(),
                command.actorRole().trim(),
                command.correlationId().trim(),
                "principal=" + principal.toPlainString() + ",currency=" + currency + ",term=" + command.termMonths(),
                LoanChoreographyTransitionEntry.GENESIS_HASH,
                now
        );

        LoanChoreographyRecord record = new LoanChoreographyRecord(
                command.tenantId(),
                choreographyId,
                command.customerId(),
                command.idempotencyKey(),
                fingerprint,
                principal,
                currency,
                command.termMonths(),
                command.creditScore(),
                dti,
                totalRepayment,
                LoanChoreographyStatus.INITIATED,
                null,
                null,
                0L,
                1L,
                entry.entryHash(),
                now,
                now
        );

        LoanChoreographyOutboxEvent outboxEvent = buildOutboxEvent(
                record, entry, command.correlationId().trim(), now
        );
        LoanChoreographyReceipt receipt = new LoanChoreographyReceipt(record, entry, outboxEvent, false);
        store.saveOrigination(record, entry, outboxEvent, SCOPE_INITIATE, command.idempotencyKey(), fingerprint, receipt);
        return receipt;
    }

    @Transactional(rollbackFor = Exception.class)
    public LoanChoreographyReceipt evaluateUnderwriting(ChoreographyTransitionCommand command) {
        validateTransitionCommand(command, false);
        String fingerprint = transitionFingerprint(SCOPE_UNDERWRITE, command);

        Optional<LoanChoreographyReceipt> replayed = checkIdempotentReplay(
                command.tenantId(), SCOPE_UNDERWRITE, command.idempotencyKey(), fingerprint
        );
        if (replayed.isPresent()) {
            return replayed.get();
        }

        LoanChoreographyRecord current = loadAndCheckVersion(command);
        if (current.status() != LoanChoreographyStatus.INITIATED) {
            throw new IllegalChoreographyTransitionException(
                    current.status(),
                    LoanChoreographyStatus.UNDERWRITING_APPROVED,
                    "Cannot evaluate underwriting from status " + current.status()
            );
        }

        List<String> declineReasons = new ArrayList<>();
        if (current.creditScore() < policy.minCreditScore()) {
            declineReasons.add("CREDIT_SCORE_BELOW_THRESHOLD");
        }
        if (current.debtToIncomeRatio().compareTo(policy.maxDebtToIncomeRatio()) > 0) {
            declineReasons.add("DTI_EXCEEDS_POLICY_LIMIT");
        }

        boolean approved = declineReasons.isEmpty();
        LoanChoreographyStatus targetStatus = approved
                ? LoanChoreographyStatus.UNDERWRITING_APPROVED
                : LoanChoreographyStatus.UNDERWRITING_DECLINED;
        String reason = approved ? null : String.join(",", declineReasons);
        String detail = approved
                ? "approved:ref=" + sanitizeRef(command.externalReference())
                : "declined:" + reason;

        return commitTransition(
                current,
                command,
                SCOPE_UNDERWRITE,
                fingerprint,
                LoanChoreographyAction.EVALUATE_UNDERWRITING,
                targetStatus,
                current.disbursementReference(),
                reason,
                detail
        );
    }

    @Transactional(rollbackFor = Exception.class)
    public LoanChoreographyReceipt executeDisbursement(ChoreographyTransitionCommand command) {
        validateTransitionCommand(command, true);
        String fingerprint = transitionFingerprint(SCOPE_DISBURSE, command);

        Optional<LoanChoreographyReceipt> replayed = checkIdempotentReplay(
                command.tenantId(), SCOPE_DISBURSE, command.idempotencyKey(), fingerprint
        );
        if (replayed.isPresent()) {
            return replayed.get();
        }

        LoanChoreographyRecord current = loadAndCheckVersion(command);
        if (current.status() != LoanChoreographyStatus.UNDERWRITING_APPROVED) {
            throw new IllegalChoreographyTransitionException(
                    current.status(),
                    LoanChoreographyStatus.DISBURSED,
                    "Cannot execute disbursement from status " + current.status()
            );
        }

        String disbursementRef = command.externalReference().trim();
        return commitTransition(
                current,
                command,
                SCOPE_DISBURSE,
                fingerprint,
                LoanChoreographyAction.EXECUTE_DISBURSEMENT,
                LoanChoreographyStatus.DISBURSED,
                disbursementRef,
                current.declineOrCompensationReason(),
                "disbursed:ref=" + disbursementRef + ",principal=" + current.principalAmount().toPlainString()
        );
    }

    @Transactional(rollbackFor = Exception.class)
    public LoanChoreographyReceipt activateServicing(ChoreographyTransitionCommand command) {
        validateTransitionCommand(command, false);
        String fingerprint = transitionFingerprint(SCOPE_SERVICING, command);

        Optional<LoanChoreographyReceipt> replayed = checkIdempotentReplay(
                command.tenantId(), SCOPE_SERVICING, command.idempotencyKey(), fingerprint
        );
        if (replayed.isPresent()) {
            return replayed.get();
        }

        LoanChoreographyRecord current = loadAndCheckVersion(command);
        if (current.status() != LoanChoreographyStatus.DISBURSED) {
            throw new IllegalChoreographyTransitionException(
                    current.status(),
                    LoanChoreographyStatus.SERVICING_ACTIVE,
                    "Cannot activate servicing from status " + current.status()
            );
        }

        return commitTransition(
                current,
                command,
                SCOPE_SERVICING,
                fingerprint,
                LoanChoreographyAction.ACTIVATE_SERVICING,
                LoanChoreographyStatus.SERVICING_ACTIVE,
                current.disbursementReference(),
                current.declineOrCompensationReason(),
                "servicing:ref=" + sanitizeRef(command.externalReference())
                        + ",totalRepayment=" + current.totalScheduledRepayment().toPlainString()
        );
    }

    @Transactional(rollbackFor = Exception.class)
    public LoanChoreographyReceipt compensateChoreography(ChoreographyTransitionCommand command) {
        validateTransitionCommand(command, true);
        String fingerprint = transitionFingerprint(SCOPE_COMPENSATE, command);

        Optional<LoanChoreographyReceipt> replayed = checkIdempotentReplay(
                command.tenantId(), SCOPE_COMPENSATE, command.idempotencyKey(), fingerprint
        );
        if (replayed.isPresent()) {
            return replayed.get();
        }

        LoanChoreographyRecord current = loadAndCheckVersion(command);
        if (current.status() != LoanChoreographyStatus.UNDERWRITING_APPROVED
                && current.status() != LoanChoreographyStatus.DISBURSED) {
            throw new IllegalChoreographyTransitionException(
                    current.status(),
                    LoanChoreographyStatus.COMPENSATED,
                    "Cannot compensate choreography from status " + current.status()
            );
        }

        String compensationReason = command.externalReference().trim();
        return commitTransition(
                current,
                command,
                SCOPE_COMPENSATE,
                fingerprint,
                LoanChoreographyAction.COMPENSATE,
                LoanChoreographyStatus.COMPENSATED,
                current.disbursementReference(),
                compensationReason,
                "compensated:reason=" + compensationReason
        );
    }

    @Transactional(readOnly = true)
    public LoanChoreographyVerificationReport verifyChoreographyAuditTrail(UUID tenantId, UUID choreographyId) {
        if (tenantId == null || choreographyId == null) {
            throw new OriginationValidationException("INVALID_LOOKUP", "tenantId and choreographyId are required");
        }
        LoanChoreographyRecord record = store.findById(tenantId, choreographyId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Loan choreography record not found for tenant=" + tenantId + " id=" + choreographyId
                ));

        List<LoanChoreographyTransitionEntry> entries = store.findTransitions(tenantId, choreographyId);
        boolean chainIntact = !entries.isEmpty();
        String expectedPrev = LoanChoreographyTransitionEntry.GENESIS_HASH;
        long expectedSeq = 1L;

        for (LoanChoreographyTransitionEntry entry : entries) {
            if (entry.sequenceNumber() != expectedSeq || !expectedPrev.equals(entry.previousHash())) {
                chainIntact = false;
                break;
            }
            String recomputed = computeTransitionHash(
                    entry.tenantId(),
                    entry.choreographyId(),
                    entry.sequenceNumber(),
                    entry.action(),
                    entry.fromStatus(),
                    entry.toStatus(),
                    entry.idempotencyKey(),
                    entry.actorRole(),
                    entry.correlationId(),
                    entry.detail(),
                    entry.previousHash(),
                    entry.recordedAt()
            );
            if (!recomputed.equals(entry.entryHash())) {
                chainIntact = false;
                break;
            }
            expectedPrev = entry.entryHash();
            expectedSeq++;
        }

        if (chainIntact && !expectedPrev.equals(record.lastTransitionHash())) {
            chainIntact = false;
        }

        BigDecimal expectedTotal = computeTotalScheduledRepayment(record.principalAmount(), record.termMonths());
        BigDecimal variance = record.totalScheduledRepayment().subtract(expectedTotal)
                .setScale(2, RoundingMode.HALF_EVEN);
        boolean principalConserved = variance.compareTo(BigDecimal.ZERO) == 0
                && record.principalAmount().compareTo(BigDecimal.ZERO) > 0;

        String summary = chainIntact && principalConserved
                ? "VERIFIED_INTACT"
                : "INTEGRITY_VIOLATION";

        return new LoanChoreographyVerificationReport(
                tenantId,
                choreographyId,
                record.status(),
                entries.size(),
                chainIntact,
                principalConserved,
                variance,
                summary
        );
    }

    private LoanChoreographyReceipt commitTransition(
            LoanChoreographyRecord current,
            ChoreographyTransitionCommand command,
            String commandScope,
            String fingerprint,
            LoanChoreographyAction action,
            LoanChoreographyStatus targetStatus,
            String disbursementReference,
            String reason,
            String detail
    ) {
        Instant now = clock.instant();
        long nextSeq = current.lastSequenceNumber() + 1L;
        LoanChoreographyTransitionEntry entry = buildTransitionEntry(
                current.tenantId(),
                current.choreographyId(),
                nextSeq,
                action,
                current.status(),
                targetStatus,
                command.idempotencyKey(),
                command.actorRole().trim(),
                command.correlationId().trim(),
                detail,
                current.lastTransitionHash(),
                now
        );

        LoanChoreographyRecord updated = new LoanChoreographyRecord(
                current.tenantId(),
                current.choreographyId(),
                current.customerId(),
                current.originationIdempotencyKey(),
                current.originationPayloadFingerprint(),
                current.principalAmount(),
                current.currency(),
                current.termMonths(),
                current.creditScore(),
                current.debtToIncomeRatio(),
                current.totalScheduledRepayment(),
                targetStatus,
                disbursementReference,
                reason,
                current.version() + 1L,
                nextSeq,
                entry.entryHash(),
                current.createdAt(),
                now
        );

        LoanChoreographyOutboxEvent outboxEvent = buildOutboxEvent(
                updated, entry, command.correlationId().trim(), now
        );
        LoanChoreographyReceipt receipt = new LoanChoreographyReceipt(updated, entry, outboxEvent, false);
        store.saveTransition(
                updated,
                command.expectedVersion(),
                entry,
                outboxEvent,
                commandScope,
                command.idempotencyKey(),
                fingerprint,
                receipt
        );
        return receipt;
    }

    private LoanChoreographyRecord loadAndCheckVersion(ChoreographyTransitionCommand command) {
        LoanChoreographyRecord current = store.findById(command.tenantId(), command.choreographyId())
                .orElseThrow(() -> new IllegalArgumentException(
                        "Loan choreography record not found for tenant=" + command.tenantId()
                                + " id=" + command.choreographyId()
                ));
        if (current.version() != command.expectedVersion()) {
            throw new OptimisticLockingFailureException(
                    "Stale choreography version: expected=" + command.expectedVersion()
                            + " actual=" + current.version()
            );
        }
        return current;
    }

    private Optional<LoanChoreographyReceipt> checkIdempotentReplay(
            UUID tenantId,
            String commandScope,
            String idempotencyKey,
            String fingerprint
    ) {
        Optional<String> existingFingerprint = store.findCommandFingerprint(tenantId, commandScope, idempotencyKey);
        if (existingFingerprint.isEmpty()) {
            return Optional.empty();
        }
        if (!existingFingerprint.get().equals(fingerprint)) {
            throw new OriginationChoreographyConflictException(
                    "IDEMPOTENCY_PAYLOAD_MISMATCH",
                    "Idempotency key already used with different payload: " + idempotencyKey
            );
        }
        LoanChoreographyReceipt original = store.findCommandReceipt(tenantId, commandScope, idempotencyKey)
                .orElseThrow(() -> new IllegalStateException("Missing receipt for idempotency key " + idempotencyKey));
        return Optional.of(new LoanChoreographyReceipt(
                original.record(),
                original.transitionEntry(),
                original.outboxEvent(),
                true
        ));
    }

    private void validateOriginationCommand(LoanOriginationCommand command) {
        if (command == null) {
            throw new OriginationValidationException("NULL_COMMAND", "Origination command must not be null");
        }
        if (command.tenantId() == null) {
            throw new OriginationValidationException("MISSING_TENANT", "tenantId must not be null");
        }
        if (command.customerId() == null) {
            throw new OriginationValidationException("MISSING_CUSTOMER", "customerId must not be null");
        }
        if (command.idempotencyKey() == null || command.idempotencyKey().isBlank()) {
            throw new OriginationValidationException("MISSING_IDEMPOTENCY_KEY", "idempotencyKey must not be blank");
        }
        if (command.principalAmount() == null) {
            throw new OriginationValidationException("INVALID_PRINCIPAL", "principal must not be null");
        }
        BigDecimal principal = command.principalAmount().setScale(2, RoundingMode.HALF_EVEN);
        if (principal.compareTo(policy.minPrincipal()) < 0 || principal.compareTo(policy.maxPrincipal()) > 0) {
            throw new OriginationValidationException(
                    "PRINCIPAL_OUT_OF_RANGE",
                    "Requested principal " + principal + " outside policy bounds ["
                            + policy.minPrincipal() + ", " + policy.maxPrincipal() + "]"
            );
        }
        if (command.currency() == null
                || !policy.allowedCurrencies().contains(command.currency().trim().toUpperCase())) {
            throw new OriginationValidationException(
                    "UNSUPPORTED_CURRENCY",
                    "Unsupported currency: " + command.currency()
            );
        }
        if (!policy.allowedTermsMonths().contains(command.termMonths())) {
            throw new OriginationValidationException(
                    "UNSUPPORTED_TERM",
                    "Unsupported loan term months: " + command.termMonths()
            );
        }
        if (command.creditScore() < 300 || command.creditScore() > 850) {
            throw new OriginationValidationException(
                    "INVALID_CREDIT_SCORE",
                    "creditScore must be in [300, 850]"
            );
        }
        if (command.monthlyIncome() == null || command.monthlyIncome().compareTo(BigDecimal.ZERO) <= 0) {
            throw new OriginationValidationException(
                    "INVALID_MONTHLY_INCOME",
                    "monthly income must be strictly positive"
            );
        }
        if (command.existingMonthlyDebt() == null || command.existingMonthlyDebt().compareTo(BigDecimal.ZERO) < 0) {
            throw new OriginationValidationException(
                    "INVALID_MONTHLY_DEBT",
                    "existing monthly debt must not be negative"
            );
        }
        if (command.actorRole() == null || command.actorRole().isBlank()) {
            throw new OriginationValidationException("MISSING_ACTOR_ROLE", "actorRole must not be blank");
        }
        if (command.correlationId() == null || command.correlationId().isBlank()) {
            throw new OriginationValidationException("MISSING_CORRELATION_ID", "correlationId must not be blank");
        }
    }

    private void validateTransitionCommand(ChoreographyTransitionCommand command, boolean requireExternalRef) {
        if (command == null) {
            throw new OriginationValidationException("NULL_COMMAND", "Transition command must not be null");
        }
        if (command.tenantId() == null) {
            throw new OriginationValidationException("MISSING_TENANT", "tenantId must not be null");
        }
        if (command.choreographyId() == null) {
            throw new OriginationValidationException("MISSING_CHOREOGRAPHY_ID", "choreographyId must not be null");
        }
        if (command.idempotencyKey() == null || command.idempotencyKey().isBlank()) {
            throw new OriginationValidationException("MISSING_IDEMPOTENCY_KEY", "idempotencyKey must not be blank");
        }
        if (command.expectedVersion() < 0L) {
            throw new OriginationValidationException("INVALID_VERSION", "expectedVersion must be >= 0");
        }
        if (requireExternalRef && (command.externalReference() == null || command.externalReference().isBlank())) {
            throw new OriginationValidationException("MISSING_REFERENCE", "externalReference must not be blank");
        }
        if (command.actorRole() == null || command.actorRole().isBlank()) {
            throw new OriginationValidationException("MISSING_ACTOR_ROLE", "actorRole must not be blank");
        }
        if (command.correlationId() == null || command.correlationId().isBlank()) {
            throw new OriginationValidationException("MISSING_CORRELATION_ID", "correlationId must not be blank");
        }
    }

    private BigDecimal computeTotalScheduledRepayment(BigDecimal principal, int termMonths) {
        BigDecimal totalInterest = principal
                .multiply(policy.defaultMonthlyRate())
                .multiply(BigDecimal.valueOf(termMonths))
                .setScale(2, RoundingMode.HALF_EVEN);
        return principal.add(totalInterest).setScale(2, RoundingMode.HALF_EVEN);
    }

    private static String transitionFingerprint(String scope, ChoreographyTransitionCommand command) {
        return sha256(
                scope + "|" + command.tenantId() + "|" + command.choreographyId() + "|"
                        + command.expectedVersion() + "|" + sanitizeRef(command.externalReference())
        );
    }

    private static String sanitizeRef(String ref) {
        return ref == null ? "" : ref.trim();
    }

    private static LoanChoreographyTransitionEntry buildTransitionEntry(
            UUID tenantId,
            UUID choreographyId,
            long sequenceNumber,
            LoanChoreographyAction action,
            LoanChoreographyStatus fromStatus,
            LoanChoreographyStatus toStatus,
            String idempotencyKey,
            String actorRole,
            String correlationId,
            String detail,
            String previousHash,
            Instant recordedAt
    ) {
        String entryHash = computeTransitionHash(
                tenantId, choreographyId, sequenceNumber, action, fromStatus, toStatus,
                idempotencyKey, actorRole, correlationId, detail, previousHash, recordedAt
        );
        return new LoanChoreographyTransitionEntry(
                tenantId,
                UUID.randomUUID(),
                choreographyId,
                sequenceNumber,
                action,
                fromStatus,
                toStatus,
                idempotencyKey,
                actorRole,
                correlationId,
                detail,
                previousHash,
                entryHash,
                recordedAt
        );
    }

    private static String computeTransitionHash(
            UUID tenantId,
            UUID choreographyId,
            long sequenceNumber,
            LoanChoreographyAction action,
            LoanChoreographyStatus fromStatus,
            LoanChoreographyStatus toStatus,
            String idempotencyKey,
            String actorRole,
            String correlationId,
            String detail,
            String previousHash,
            Instant recordedAt
    ) {
        String canonical = tenantId + "|" + choreographyId + "|" + sequenceNumber + "|"
                + action + "|" + (fromStatus == null ? "NONE" : fromStatus) + "|" + toStatus + "|"
                + idempotencyKey + "|" + actorRole + "|" + correlationId + "|" + detail + "|"
                + previousHash + "|" + recordedAt;
        return sha256(canonical);
    }

    private static LoanChoreographyOutboxEvent buildOutboxEvent(
            LoanChoreographyRecord record,
            LoanChoreographyTransitionEntry entry,
            String correlationId,
            Instant createdAt
    ) {
        String payloadJson = "{\"choreographyId\":\"" + record.choreographyId()
                + "\",\"status\":\"" + record.status()
                + "\",\"action\":\"" + entry.action()
                + "\",\"sequenceNumber\":" + entry.sequenceNumber()
                + ",\"principal\":\"" + record.principalAmount().toPlainString()
                + "\",\"currency\":\"" + record.currency()
                + "\",\"entryHash\":\"" + entry.entryHash() + "\"}";
        return new LoanChoreographyOutboxEvent(
                record.tenantId(),
                UUID.randomUUID(),
                record.choreographyId(),
                LoanChoreographyOutboxEvent.EVENT_TYPE,
                record.status(),
                correlationId,
                payloadJson,
                createdAt
        );
    }

    private static String sha256(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }
}
