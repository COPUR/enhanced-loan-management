package com.loanmanagement.runtime.repayment.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * Append-only, tamper-evident SHA-256 hash-chained journal entry for repayment reconciliation idempotency transitions.
 */
public record RepaymentIdempotencyEvent(
        UUID eventId,
        UUID tenantId,
        UUID recordId,
        UUID loanId,
        long eventSequence,
        RepaymentIdempotencyEventType eventType,
        String idempotencyKey,
        String payloadFingerprint,
        String actorRole,
        String correlationId,
        String detail,
        String previousHash,
        String entryHash,
        Instant recordedAt
) {
    public static final String GENESIS_HASH = "GENESIS";

    public RepaymentIdempotencyEvent {
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(recordId, "recordId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        if (eventSequence < 1L) {
            throw new IllegalArgumentException("eventSequence must be >= 1");
        }
        Objects.requireNonNull(eventType, "eventType must not be null");
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        Objects.requireNonNull(payloadFingerprint, "payloadFingerprint must not be null");
        Objects.requireNonNull(actorRole, "actorRole must not be null");
        Objects.requireNonNull(correlationId, "correlationId must not be null");
        Objects.requireNonNull(detail, "detail must not be null");
        Objects.requireNonNull(previousHash, "previousHash must not be null");
        Objects.requireNonNull(entryHash, "entryHash must not be null");
        Objects.requireNonNull(recordedAt, "recordedAt must not be null");
    }

    public static String computeEntryHash(
            UUID tenantId,
            UUID recordId,
            UUID loanId,
            long eventSequence,
            RepaymentIdempotencyEventType eventType,
            String idempotencyKey,
            String payloadFingerprint,
            String actorRole,
            String correlationId,
            String detail,
            String previousHash,
            Instant recordedAt
    ) {
        String canonical = String.join(
                "|",
                tenantId.toString(),
                recordId.toString(),
                loanId.toString(),
                Long.toString(eventSequence),
                eventType.name(),
                idempotencyKey,
                payloadFingerprint,
                actorRole,
                correlationId,
                detail,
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
}
