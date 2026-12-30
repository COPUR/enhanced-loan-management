package com.loanmanagement.runtime.repayment.concurrency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * Tamper-evident SHA-256 hash-chained concurrency audit event for loan repayment reconciliation.
 */
public record RepaymentConcurrencyEvent(
        UUID eventId,
        UUID tenantId,
        UUID loanId,
        long sequenceNumber,
        RepaymentConcurrencyEventType eventType,
        String idempotencyKey,
        long observedVersion,
        int versionRetriesUsed,
        String detail,
        String previousHash,
        String entryHash,
        Instant recordedAt
) {

    public static final String GENESIS_HASH = "GENESIS";

    public RepaymentConcurrencyEvent {
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        if (sequenceNumber < 1L) {
            throw new IllegalArgumentException("sequenceNumber must be >= 1");
        }
        Objects.requireNonNull(eventType, "eventType must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        if (observedVersion < 0L) {
            throw new IllegalArgumentException("observedVersion must be >= 0");
        }
        if (versionRetriesUsed < 0) {
            throw new IllegalArgumentException("versionRetriesUsed must be >= 0");
        }
        Objects.requireNonNull(detail, "detail must not be null");
        Objects.requireNonNull(previousHash, "previousHash must not be null");
        Objects.requireNonNull(entryHash, "entryHash must not be null");
        Objects.requireNonNull(recordedAt, "recordedAt must not be null");
    }

    public static String computeEntryHash(
            UUID tenantId,
            UUID loanId,
            long sequenceNumber,
            RepaymentConcurrencyEventType eventType,
            String idempotencyKey,
            long observedVersion,
            int versionRetriesUsed,
            String detail,
            String previousHash,
            Instant recordedAt
    ) {
        String canonical = tenantId + "|" + loanId + "|" + sequenceNumber + "|" + eventType.name()
                + "|" + idempotencyKey + "|" + observedVersion + "|" + versionRetriesUsed
                + "|" + detail + "|" + previousHash + "|" + recordedAt.toString();
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashed);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
