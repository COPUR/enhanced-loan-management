package com.loanmanagement.runtime.repayment.audittrail;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Cryptographic retention-locked checkpoint sealing a contiguous sequence range
 * {@code [fromSequence..toSequence]} of repayment reconciliation audit trail records.
 */
public record RepaymentAuditCheckpoint(
        UUID checkpointId,
        UUID tenantId,
        UUID loanId,
        long checkpointNumber,
        long fromSequence,
        long toSequence,
        String checkpointRootHash,
        BigDecimal cumulativePrincipalPaid,
        BigDecimal cumulativeInterestPaid,
        BigDecimal remainingPrincipal,
        BigDecimal remainingInterest,
        String sealedByRole,
        String correlationId,
        Instant sealedAt,
        Instant retentionLockedUntil
) {

    public RepaymentAuditCheckpoint {
        Objects.requireNonNull(checkpointId, "checkpointId must not be null");
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        if (checkpointNumber < 1L) {
            throw new IllegalArgumentException("checkpointNumber must be >= 1");
        }
        if (fromSequence < 1L || toSequence < fromSequence) {
            throw new IllegalArgumentException("checkpoint sequence range must satisfy 1 <= fromSequence <= toSequence");
        }
        if (checkpointRootHash == null || checkpointRootHash.length() != 64) {
            throw new IllegalArgumentException("checkpointRootHash must be a 64-character hex digest");
        }
        cumulativePrincipalPaid = requireNonNegativeMoney(cumulativePrincipalPaid, "cumulativePrincipalPaid");
        cumulativeInterestPaid = requireNonNegativeMoney(cumulativeInterestPaid, "cumulativeInterestPaid");
        remainingPrincipal = requireNonNegativeMoney(remainingPrincipal, "remainingPrincipal");
        remainingInterest = requireNonNegativeMoney(remainingInterest, "remainingInterest");
        if (sealedByRole == null || sealedByRole.isBlank()) {
            throw new IllegalArgumentException("sealedByRole must not be blank");
        }
        if (correlationId == null || correlationId.isBlank()) {
            throw new IllegalArgumentException("correlationId must not be blank");
        }
        Objects.requireNonNull(sealedAt, "sealedAt must not be null");
        Objects.requireNonNull(retentionLockedUntil, "retentionLockedUntil must not be null");
        if (!retentionLockedUntil.isAfter(sealedAt)) {
            throw new IllegalArgumentException("retentionLockedUntil must be strictly after sealedAt");
        }
    }

    public static String computeCheckpointRootHash(
            UUID tenantId,
            UUID loanId,
            long checkpointNumber,
            long fromSequence,
            long toSequence,
            List<String> recordHashes
    ) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(recordHashes, "recordHashes must not be null");
        if (recordHashes.isEmpty()) {
            throw new IllegalArgumentException("recordHashes must not be empty");
        }
        String joinedHashes = String.join(",", recordHashes);
        String canonical = String.join(
                "|",
                "CHECKPOINT_V1",
                tenantId.toString(),
                loanId.toString(),
                Long.toString(checkpointNumber),
                Long.toString(fromSequence),
                Long.toString(toSequence),
                joinedHashes
        );
        return RepaymentAuditTrailRecord.sha256Hex(canonical);
    }

    private static BigDecimal requireNonNegativeMoney(BigDecimal value, String field) {
        Objects.requireNonNull(value, field + " must not be null");
        if (value.signum() < 0) {
            throw new IllegalArgumentException(field + " must not be negative");
        }
        return value.setScale(2, RoundingMode.HALF_EVEN);
    }
}
