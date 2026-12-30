package com.loanmanagement.runtime.feewaiver;

import jakarta.persistence.OptimisticLockException;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * ELMS-140: Early loan repayment fee calculation & hardship fee waiver governance service.
 * Enforces BigDecimal HALF_EVEN fee math, tenant policy limits, role authorization,
 * @Version optimistic locking, and atomic outbox emission of evt.ln.loan.fee-waived.v1.
 */
public class EarlyRepaymentFeeWaiverService {

    public static final String EVENT_FEE_WAIVED = "evt.ln.loan.fee-waived.v1";
    private static final Set<String> AUTHORIZED_WAIVER_ROLES = Set.of("ROLE_WAIVER_APPROVER", "ROLE_LEND_OPS_ADMIN");

    private final FeeWaiverStore store;

    public EarlyRepaymentFeeWaiverService(FeeWaiverStore store) {
        this.store = Objects.requireNonNull(store, "store must not be null");
    }

    public BigDecimal calculateEarlyRepaymentFee(BigDecimal prepaidPrincipal, BigDecimal feeRate) {
        Objects.requireNonNull(prepaidPrincipal, "prepaidPrincipal must not be null");
        Objects.requireNonNull(feeRate, "feeRate must not be null");
        if (prepaidPrincipal.compareTo(BigDecimal.ZERO) <= 0 || feeRate.compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("Principal must be positive and feeRate non-negative");
        }
        return prepaidPrincipal.multiply(feeRate).setScale(2, RoundingMode.HALF_EVEN);
    }

    @Transactional
    public FeeWaiverResult applyHardshipWaiver(
            UUID tenantId,
            String loanId,
            BigDecimal waiverAmount,
            String hardshipReason,
            String callerRole,
            long expectedVersion,
            String idempotencyKey) {
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        Objects.requireNonNull(loanId, "loanId must not be null");
        Objects.requireNonNull(waiverAmount, "waiverAmount must not be null");

        if (callerRole == null || !AUTHORIZED_WAIVER_ROLES.contains(callerRole)) {
            throw new SecurityException("Unauthorized role for hardship fee waiver: " + callerRole);
        }
        if (hardshipReason == null || hardshipReason.isBlank()) {
            throw new IllegalArgumentException("Hardship reason is required");
        }
        if (waiverAmount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new IllegalArgumentException("Waiver amount must be positive");
        }

        FeeLedgerRecord current = store.findByTenantAndLoanId(tenantId, loanId)
                .orElseThrow(() -> {
                    if (store.existsForAnyTenant(loanId)) {
                        return new SecurityException("Cross-tenant access denied for loan " + loanId);
                    }
                    return new IllegalArgumentException("Fee ledger not found for loan: " + loanId);
                });

        if (current.version() != expectedVersion) {
            throw new OptimisticLockException(
                    "Stale version " + expectedVersion + " (current=" + current.version() + ") for loan " + loanId);
        }
        if (waiverAmount.compareTo(current.tenantWaiverPolicyLimit()) > 0) {
            throw new SecurityException(
                    "Waiver amount " + waiverAmount + " exceeds tenant policy limit " + current.tenantWaiverPolicyLimit());
        }
        if (waiverAmount.compareTo(current.outstandingFee()) > 0) {
            throw new IllegalArgumentException(
                    "Waiver amount " + waiverAmount + " exceeds outstanding fee " + current.outstandingFee());
        }

        BigDecimal remainingFee = current.outstandingFee().subtract(waiverAmount).setScale(2, RoundingMode.HALF_EVEN);
        long nextVersion = current.version() + 1;
        FeeLedgerRecord updated = new FeeLedgerRecord(
                tenantId, loanId, remainingFee, current.tenantWaiverPolicyLimit(), nextVersion);

        String payload = String.format(
                "{\"eventType\":\"%s\",\"tenantId\":\"%s\",\"loanId\":\"%s\",\"waivedAmount\":\"%s\",\"remainingFee\":\"%s\",\"reason\":\"%s\",\"version\":%d}",
                EVENT_FEE_WAIVED, tenantId, loanId, waiverAmount.toPlainString(),
                remainingFee.toPlainString(), hardshipReason, nextVersion);

        FeeWaiverOutboxEvent outboxEvent = new FeeWaiverOutboxEvent(
                UUID.randomUUID(),
                tenantId,
                loanId,
                EVENT_FEE_WAIVED,
                idempotencyKey,
                payload,
                Instant.now());

        store.saveFeeLedgerAndOutboxAtomically(updated, expectedVersion, outboxEvent);

        return new FeeWaiverResult(
                loanId,
                waiverAmount.setScale(2, RoundingMode.HALF_EVEN),
                remainingFee,
                nextVersion,
                EVENT_FEE_WAIVED);
    }
}
