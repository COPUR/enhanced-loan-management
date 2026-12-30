package com.loanmanagement.runtime.disbursement.recovery;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * Append-only SHA-256 hash-chained record of a single loan disbursement recovery attempt.
 */
public record DisbursementRecoveryAttempt(
        UUID attemptId,
        UUID tenantId,
        UUID recoveryId,
        UUID loanId,
        int attemptNumber,
        DisbursementRecoveryAttemptOutcome outcome,
        String errorCode,
        long backoffMillis,
        String previousHash,
        String entryHash,
        Instant recordedAt
) {
    public static final String GENESIS_HASH = "GENESIS";

    public DisbursementRecoveryAttempt {
        Objects.requireNonNull(attemptId, "attemptId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(recoveryId, "recoveryId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        if (attemptNumber < 1) {
            throw new IllegalArgumentException("attemptNumber must be at least 1");
        }
        Objects.requireNonNull(outcome, "outcome must not be null");
        Objects.requireNonNull(errorCode, "errorCode must not be null");
        if (backoffMillis < 0L) {
            throw new IllegalArgumentException("backoffMillis must not be negative");
        }
        Objects.requireNonNull(previousHash, "previousHash must not be null");
        Objects.requireNonNull(entryHash, "entryHash must not be null");
        Objects.requireNonNull(recordedAt, "recordedAt must not be null");
    }

    public static String computeEntryHash(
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
        String canonical = String.join(
                "|",
                tenantId.toString(),
                recoveryId.toString(),
                loanId.toString(),
                Integer.toString(attemptNumber),
                outcome.name(),
                errorCode,
                Long.toString(backoffMillis),
                previousHash,
                recordedAt.toString()
        );
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }
}
