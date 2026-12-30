package com.loanmanagement.runtime.repayment.audit;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable SHA-256 hash-chained audit trail record for a loan repayment schedule reconciliation transition.
 */
public record RepaymentAuditEntry(
        UUID auditEntryId,
        UUID tenantId,
        UUID loanId,
        long sequenceNumber,
        RepaymentAuditTransitionType transitionType,
        RepaymentAuditOutcomeStatus outcome,
        String idempotencyKey,
        String payloadFingerprint,
        BigDecimal paymentAmount,
        BigDecimal principalApplied,
        BigDecimal interestApplied,
        BigDecimal remainingPrincipalAfter,
        BigDecimal remainingInterestAfter,
        String currency,
        String actorRole,
        String correlationId,
        String previousHash,
        String entryHash,
        Instant recordedAt
) {
    public static final String GENESIS_HASH = "GENESIS";

    public RepaymentAuditEntry {
        Objects.requireNonNull(auditEntryId, "auditEntryId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        if (sequenceNumber < 1L) {
            throw new IllegalArgumentException("sequenceNumber must be >= 1");
        }
        Objects.requireNonNull(transitionType, "transitionType must not be null");
        Objects.requireNonNull(outcome, "outcome must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(payloadFingerprint, "payloadFingerprint must not be null");
        Objects.requireNonNull(paymentAmount, "paymentAmount must not be null");
        Objects.requireNonNull(principalApplied, "principalApplied must not be null");
        Objects.requireNonNull(interestApplied, "interestApplied must not be null");
        Objects.requireNonNull(remainingPrincipalAfter, "remainingPrincipalAfter must not be null");
        Objects.requireNonNull(remainingInterestAfter, "remainingInterestAfter must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        Objects.requireNonNull(actorRole, "actorRole must not be null");
        Objects.requireNonNull(correlationId, "correlationId must not be null");
        Objects.requireNonNull(previousHash, "previousHash must not be null");
        Objects.requireNonNull(entryHash, "entryHash must not be null");
        Objects.requireNonNull(recordedAt, "recordedAt must not be null");
    }

    public static String computeEntryHash(
            UUID tenantId,
            UUID loanId,
            long sequenceNumber,
            RepaymentAuditTransitionType transitionType,
            RepaymentAuditOutcomeStatus outcome,
            String idempotencyKey,
            String payloadFingerprint,
            BigDecimal paymentAmount,
            BigDecimal principalApplied,
            BigDecimal interestApplied,
            BigDecimal remainingPrincipalAfter,
            BigDecimal remainingInterestAfter,
            String currency,
            String actorRole,
            String correlationId,
            String previousHash,
            Instant recordedAt
    ) {
        String canonical = String.join(
                "|",
                tenantId.toString(),
                loanId.toString(),
                Long.toString(sequenceNumber),
                transitionType.name(),
                outcome.name(),
                idempotencyKey,
                payloadFingerprint,
                scale(paymentAmount),
                scale(principalApplied),
                scale(interestApplied),
                scale(remainingPrincipalAfter),
                scale(remainingInterestAfter),
                currency,
                actorRole,
                correlationId,
                previousHash,
                recordedAt.toString()
        );
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }

    private static String scale(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.HALF_EVEN).toPlainString();
    }
}
