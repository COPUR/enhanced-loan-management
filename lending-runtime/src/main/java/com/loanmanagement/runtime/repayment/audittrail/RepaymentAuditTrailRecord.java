package com.loanmanagement.runtime.repayment.audittrail;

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
 * Immutable, SHA-256 hash-chained audit trail record capturing before/after principal-interest
 * balances, schedule digests, and ledger versions for every auditable repayment transition.
 */
public record RepaymentAuditTrailRecord(
        UUID recordId,
        UUID tenantId,
        UUID loanId,
        long trailSequence,
        RepaymentAuditTrailTransitionType transitionType,
        String idempotencyKey,
        String payloadFingerprint,
        BigDecimal paymentAmount,
        BigDecimal principalApplied,
        BigDecimal interestApplied,
        BigDecimal remainingPrincipalBefore,
        BigDecimal remainingPrincipalAfter,
        BigDecimal remainingInterestBefore,
        BigDecimal remainingInterestAfter,
        String scheduleDigestBefore,
        String scheduleDigestAfter,
        long ledgerVersionBefore,
        long ledgerVersionAfter,
        String currency,
        String actorRole,
        String correlationId,
        String previousHash,
        String recordHash,
        Instant recordedAt
) {

    public static final String GENESIS_HASH = "GENESIS";

    public RepaymentAuditTrailRecord {
        Objects.requireNonNull(recordId, "recordId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        if (trailSequence < 1L) {
            throw new IllegalArgumentException("trailSequence must be >= 1");
        }
        Objects.requireNonNull(transitionType, "transitionType must not be null");
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey must not be blank");
        }
        if (payloadFingerprint == null || payloadFingerprint.isBlank()) {
            throw new IllegalArgumentException("payloadFingerprint must not be blank");
        }
        paymentAmount = requireNonNegativeMoney(paymentAmount, "paymentAmount");
        principalApplied = requireNonNegativeMoney(principalApplied, "principalApplied");
        interestApplied = requireNonNegativeMoney(interestApplied, "interestApplied");
        remainingPrincipalBefore = requireNonNegativeMoney(remainingPrincipalBefore, "remainingPrincipalBefore");
        remainingPrincipalAfter = requireNonNegativeMoney(remainingPrincipalAfter, "remainingPrincipalAfter");
        remainingInterestBefore = requireNonNegativeMoney(remainingInterestBefore, "remainingInterestBefore");
        remainingInterestAfter = requireNonNegativeMoney(remainingInterestAfter, "remainingInterestAfter");
        if (scheduleDigestBefore == null || scheduleDigestBefore.isBlank()) {
            throw new IllegalArgumentException("scheduleDigestBefore must not be blank");
        }
        if (scheduleDigestAfter == null || scheduleDigestAfter.isBlank()) {
            throw new IllegalArgumentException("scheduleDigestAfter must not be blank");
        }
        if (ledgerVersionBefore < 0L || ledgerVersionAfter < 0L) {
            throw new IllegalArgumentException("ledger versions must be >= 0");
        }
        if (currency == null || !currency.matches("[A-Z]{3}")) {
            throw new IllegalArgumentException("currency must be a 3-letter ISO code");
        }
        if (actorRole == null || actorRole.isBlank()) {
            throw new IllegalArgumentException("actorRole must not be blank");
        }
        if (correlationId == null || correlationId.isBlank()) {
            throw new IllegalArgumentException("correlationId must not be blank");
        }
        if (previousHash == null || previousHash.isBlank()) {
            throw new IllegalArgumentException("previousHash must not be blank");
        }
        if (recordHash == null || recordHash.length() != 64) {
            throw new IllegalArgumentException("recordHash must be a 64-character hex digest");
        }
        Objects.requireNonNull(recordedAt, "recordedAt must not be null");
    }

    public static String computeRecordHash(
            UUID tenantId,
            UUID loanId,
            long trailSequence,
            RepaymentAuditTrailTransitionType transitionType,
            String idempotencyKey,
            String payloadFingerprint,
            BigDecimal paymentAmount,
            BigDecimal principalApplied,
            BigDecimal interestApplied,
            BigDecimal remainingPrincipalBefore,
            BigDecimal remainingPrincipalAfter,
            BigDecimal remainingInterestBefore,
            BigDecimal remainingInterestAfter,
            String scheduleDigestBefore,
            String scheduleDigestAfter,
            long ledgerVersionBefore,
            long ledgerVersionAfter,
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
                Long.toString(trailSequence),
                transitionType.name(),
                idempotencyKey,
                payloadFingerprint,
                scale(paymentAmount).toPlainString(),
                scale(principalApplied).toPlainString(),
                scale(interestApplied).toPlainString(),
                scale(remainingPrincipalBefore).toPlainString(),
                scale(remainingPrincipalAfter).toPlainString(),
                scale(remainingInterestBefore).toPlainString(),
                scale(remainingInterestAfter).toPlainString(),
                scheduleDigestBefore,
                scheduleDigestAfter,
                Long.toString(ledgerVersionBefore),
                Long.toString(ledgerVersionAfter),
                currency,
                actorRole,
                correlationId,
                previousHash,
                recordedAt.toString()
        );
        return sha256Hex(canonical);
    }

    private static BigDecimal requireNonNegativeMoney(BigDecimal value, String field) {
        Objects.requireNonNull(value, field + " must not be null");
        if (value.signum() < 0) {
            throw new IllegalArgumentException(field + " must not be negative");
        }
        return scale(value);
    }

    private static BigDecimal scale(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_EVEN);
    }

    static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }
}
