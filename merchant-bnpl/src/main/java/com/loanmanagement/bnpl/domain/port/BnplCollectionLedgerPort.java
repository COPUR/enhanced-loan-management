package com.loanmanagement.bnpl.domain.port;

import com.loanmanagement.bnpl.domain.model.BnplFundingRail;
import com.loanmanagement.bnpl.domain.model.BnplInstalmentStatus;

import java.time.Instant;

public interface BnplCollectionLedgerPort {

    boolean tryClaimForCollection(
            String purchaseId,
            int instalmentNumber,
            BnplFundingRail fundingRail,
            String fundingRef,
            long amountMinorUnits,
            Instant leaseExpiresAt,
            Instant now);

    void markCollected(
            String purchaseId,
            int instalmentNumber,
            String collectionRef,
            Instant now);

    void markFailed(
            String purchaseId,
            int instalmentNumber,
            String reasonCode,
            int retryAttempt,
            BnplInstalmentStatus nextStatus,
            Instant nextRetryAtUtc,
            Instant now);

    void resetRetryBackoff(
            String purchaseId,
            int instalmentNumber,
            BnplFundingRail fundingRail,
            String fundingRef,
            Instant now);
}
