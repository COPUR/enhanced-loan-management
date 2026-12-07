package com.loanmanagement.bnpl.infrastructure.adapter.persistence;

import com.loanmanagement.bnpl.domain.model.BnplFundingRail;
import com.loanmanagement.bnpl.domain.model.BnplInstalmentStatus;
import com.loanmanagement.bnpl.domain.port.BnplCollectionLedgerPort;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

@Repository
public class InMemoryBnplCollectionLedger implements BnplCollectionLedgerPort {

    private enum EntryStatus {
        IN_PROGRESS,
        COLLECTED,
        RETRY_PENDING,
        FAILED
    }

    private record LedgerEntry(
            EntryStatus status,
            int attemptCount,
            BnplFundingRail fundingRail,
            String fundingRef,
            long amountMinorUnits,
            String collectionRef,
            String lastReasonCode,
            Instant nextRetryAtUtc,
            Instant leaseExpiresAt,
            Instant updatedAt
    ) {
    }

    private final Map<String, LedgerEntry> entries = new ConcurrentHashMap<>();

    @Override
    public boolean tryClaimForCollection(
            String purchaseId,
            int instalmentNumber,
            BnplFundingRail fundingRail,
            String fundingRef,
            long amountMinorUnits,
            Instant leaseExpiresAt,
            Instant now) {
        String key = key(purchaseId, instalmentNumber);
        AtomicBoolean claimed = new AtomicBoolean(false);
        entries.compute(key, (k, existing) -> {
            if (existing == null) {
                claimed.set(true);
                return new LedgerEntry(
                        EntryStatus.IN_PROGRESS, 1, fundingRail, fundingRef, amountMinorUnits,
                        null, null, null, leaseExpiresAt, now);
            }
            if (existing.status() == EntryStatus.COLLECTED || existing.status() == EntryStatus.FAILED) {
                return existing;
            }
            if (existing.status() == EntryStatus.IN_PROGRESS
                    && existing.leaseExpiresAt() != null
                    && existing.leaseExpiresAt().isAfter(now)) {
                return existing;
            }
            claimed.set(true);
            return new LedgerEntry(
                    EntryStatus.IN_PROGRESS,
                    existing.attemptCount() + 1,
                    fundingRail,
                    fundingRef,
                    amountMinorUnits,
                    null,
                    existing.lastReasonCode(),
                    existing.nextRetryAtUtc(),
                    leaseExpiresAt,
                    now);
        });
        return claimed.get();
    }

    @Override
    public void markCollected(String purchaseId, int instalmentNumber, String collectionRef, Instant now) {
        entries.computeIfPresent(key(purchaseId, instalmentNumber), (k, existing) -> new LedgerEntry(
                EntryStatus.COLLECTED,
                existing.attemptCount(),
                existing.fundingRail(),
                existing.fundingRef(),
                existing.amountMinorUnits(),
                collectionRef,
                null,
                null,
                null,
                now));
    }

    @Override
    public void markFailed(
            String purchaseId,
            int instalmentNumber,
            String reasonCode,
            int retryAttempt,
            BnplInstalmentStatus nextStatus,
            Instant nextRetryAtUtc,
            Instant now) {
        EntryStatus entryStatus = nextStatus == BnplInstalmentStatus.FAILED
                ? EntryStatus.FAILED
                : EntryStatus.RETRY_PENDING;
        entries.computeIfPresent(key(purchaseId, instalmentNumber), (k, existing) -> new LedgerEntry(
                entryStatus,
                Math.max(existing.attemptCount(), retryAttempt),
                existing.fundingRail(),
                existing.fundingRef(),
                existing.amountMinorUnits(),
                null,
                reasonCode,
                nextRetryAtUtc,
                null,
                now));
    }

    @Override
    public void resetRetryBackoff(
            String purchaseId,
            int instalmentNumber,
            BnplFundingRail fundingRail,
            String fundingRef,
            Instant now) {
        entries.computeIfPresent(key(purchaseId, instalmentNumber), (k, existing) -> {
            if (existing.status() != EntryStatus.RETRY_PENDING) {
                return existing;
            }
            return new LedgerEntry(
                    EntryStatus.RETRY_PENDING,
                    existing.attemptCount(),
                    fundingRail,
                    fundingRef,
                    existing.amountMinorUnits(),
                    null,
                    existing.lastReasonCode(),
                    now,
                    null,
                    now);
        });
    }

    public void clear() {
        entries.clear();
    }

    private static String key(String purchaseId, int instalmentNumber) {
        return purchaseId + "#" + instalmentNumber;
    }
}
