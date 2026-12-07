package com.loanmanagement.bnpl.domain.model;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;

public class BnplInstalment {

    private final int instalmentNumber;
    private final LocalDate dueDate;
    private final long amountMinorUnits;
    private BnplInstalmentStatus status;
    private int retryAttempt;
    private String collectionRef;
    private String lastFailureReason;
    private Instant nextRetryAtUtc;
    private Instant updatedAt;

    public BnplInstalment(int instalmentNumber, LocalDate dueDate, long amountMinorUnits, Instant now) {
        this(instalmentNumber, dueDate, amountMinorUnits, BnplInstalmentStatus.SCHEDULED, 0, null, null, null, now);
    }

    private BnplInstalment(
            int instalmentNumber,
            LocalDate dueDate,
            long amountMinorUnits,
            BnplInstalmentStatus status,
            int retryAttempt,
            String collectionRef,
            String lastFailureReason,
            Instant nextRetryAtUtc,
            Instant updatedAt) {
        if (instalmentNumber <= 0 || amountMinorUnits <= 0) {
            throw new IllegalArgumentException("Instalment number and amount must be positive");
        }
        this.instalmentNumber = instalmentNumber;
        this.dueDate = Objects.requireNonNull(dueDate, "dueDate must not be null");
        this.amountMinorUnits = amountMinorUnits;
        this.status = Objects.requireNonNull(status, "status must not be null");
        this.retryAttempt = retryAttempt;
        this.collectionRef = collectionRef;
        this.lastFailureReason = lastFailureReason;
        this.nextRetryAtUtc = nextRetryAtUtc;
        this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }

    public static BnplInstalment rehydrate(
            int instalmentNumber,
            LocalDate dueDate,
            long amountMinorUnits,
            BnplInstalmentStatus status,
            int retryAttempt,
            String collectionRef,
            String lastFailureReason,
            Instant nextRetryAtUtc,
            Instant updatedAt) {
        return new BnplInstalment(
                instalmentNumber,
                dueDate,
                amountMinorUnits,
                status,
                retryAttempt,
                collectionRef,
                lastFailureReason,
                nextRetryAtUtc,
                updatedAt);
    }

    public boolean isDueOnOrBefore(LocalDate asOfDate, Instant now) {
        Objects.requireNonNull(asOfDate, "asOfDate must not be null");
        Objects.requireNonNull(now, "now must not be null");
        if (dueDate.isAfter(asOfDate)) {
            return false;
        }
        if (status == BnplInstalmentStatus.SCHEDULED) {
            return true;
        }
        if (status == BnplInstalmentStatus.RETRY_PENDING) {
            return nextRetryAtUtc == null || !now.isBefore(nextRetryAtUtc);
        }
        return false;
    }

    public void markCollected(String collectionRef, Instant now) {
        this.collectionRef = Objects.requireNonNull(collectionRef, "collectionRef must not be null");
        this.status = BnplInstalmentStatus.COLLECTED;
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
    }

    public void markCollectionFailed(String reasonCode, int maxRetries, Instant nextRetryAtUtc, Instant now) {
        this.retryAttempt++;
        this.lastFailureReason = Objects.requireNonNull(reasonCode, "reasonCode must not be null");
        this.nextRetryAtUtc = Objects.requireNonNull(nextRetryAtUtc, "nextRetryAtUtc must not be null");
        this.status = this.retryAttempt >= maxRetries
                ? BnplInstalmentStatus.FAILED
                : BnplInstalmentStatus.RETRY_PENDING;
        this.updatedAt = Objects.requireNonNull(now, "now must not be null");
    }

    public void resetRetryBackoff(Instant now) {
        if (this.status == BnplInstalmentStatus.RETRY_PENDING) {
            this.nextRetryAtUtc = Objects.requireNonNull(now, "now must not be null");
            this.updatedAt = now;
        }
    }

    public int getInstalmentNumber() {
        return instalmentNumber;
    }

    public LocalDate getDueDate() {
        return dueDate;
    }

    public long getAmountMinorUnits() {
        return amountMinorUnits;
    }

    public BnplInstalmentStatus getStatus() {
        return status;
    }

    public int getRetryAttempt() {
        return retryAttempt;
    }

    public String getCollectionRef() {
        return collectionRef;
    }

    public String getLastFailureReason() {
        return lastFailureReason;
    }

    public Instant getNextRetryAtUtc() {
        return nextRetryAtUtc;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
