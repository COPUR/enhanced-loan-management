package com.loanmanagement.bnpl.domain;

import com.loanmanagement.bnpl.domain.model.BnplFundingRail;
import com.loanmanagement.bnpl.domain.model.BnplInstalment;
import com.loanmanagement.bnpl.domain.model.BnplInstalmentStatus;
import com.loanmanagement.bnpl.domain.model.BnplLimitId;
import com.loanmanagement.bnpl.domain.model.BnplPurchase;
import com.loanmanagement.bnpl.domain.model.BnplPurchaseId;
import com.loanmanagement.bnpl.domain.model.MerchantBnplLimit;
import com.loanmanagement.bnpl.domain.port.BnplFundingCollectionPort;
import com.loanmanagement.bnpl.infrastructure.adapter.funding.SimulatedInFamilyFundingAdapter;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplCollectionLedger;
import com.loanmanagement.bnpl.infrastructure.adapter.persistence.InMemoryBnplPurchaseRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MerchantBnplDomainTest {

    private static final Instant NOW = Instant.parse("2026-12-05T09:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 5);

    @Test
    void assignsLimitComputesRemainderSafeScheduleAndUpdatesUtilizationOnCollection() {
        MerchantBnplLimit limit = MerchantBnplLimit.assign(
                BnplLimitId.of("BNPL-LIM-1"),
                "CUST-BNPL-1",
                "MERCH-HB-01",
                100_000L,
                "TRY",
                12,
                true,
                NOW);

        assertThat(limit.getAvailableMinorUnits()).isEqualTo(100_000L);

        BnplPurchase purchase = limit.authorizePurchase(
                BnplPurchaseId.of("BNPL-PUR-1"),
                "ORD-1001",
                10_000L,
                "TRY",
                3,
                BnplFundingRail.SAVED_CARD,
                "card-tok-01",
                TODAY,
                NOW.plusSeconds(10));

        assertThat(limit.getUtilizedMinorUnits()).isEqualTo(10_000L);
        assertThat(limit.getAvailableMinorUnits()).isEqualTo(90_000L);
        assertThat(purchase.getSchedule()).extracting(BnplInstalment::getAmountMinorUnits)
                .containsExactly(3_334L, 3_333L, 3_333L);
        assertThat(purchase.getSchedule().stream().mapToLong(BnplInstalment::getAmountMinorUnits).sum())
                .isEqualTo(10_000L);
        assertThat(purchase.getSchedule().getFirst().getDueDate()).isEqualTo(LocalDate.of(2027, 1, 5));

        BnplInstalment firstDue = purchase.getSchedule().getFirst();
        firstDue.markCollected("COL-001", NOW.plusSeconds(3600));
        limit.releaseUtilized(firstDue.getAmountMinorUnits());

        assertThat(firstDue.getStatus()).isEqualTo(BnplInstalmentStatus.COLLECTED);
        assertThat(limit.getUtilizedMinorUnits()).isEqualTo(6_666L);
        assertThat(limit.getAvailableMinorUnits()).isEqualTo(93_334L);
    }

    @Test
    void rejectsExcessInstalmentsInsufficientLimitMissingConsentAndTracksRetryFailure() {
        assertThatThrownBy(() -> MerchantBnplLimit.assign(
                BnplLimitId.of("BNPL-NC"), "C1", "M1", 10_000L, "TRY", 12, false, NOW))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Consent");

        assertThatThrownBy(() -> MerchantBnplLimit.assign(
                BnplLimitId.of("BNPL-MAX"), "C1", "M1", 10_000L, "TRY", 13, true, NOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("12");

        MerchantBnplLimit limit = MerchantBnplLimit.assign(
                BnplLimitId.of("BNPL-LIM-2"), "C2", "M2", 5_000L, "TRY", 6, true, NOW);

        assertThatThrownBy(() -> limit.authorizePurchase(
                BnplPurchaseId.of("P1"), "ORD-1", 6_000L, "TRY", 3, BnplFundingRail.FAMILY_WALLET, "WAL-1", TODAY, NOW))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("available");

        assertThatThrownBy(() -> limit.authorizePurchase(
                BnplPurchaseId.of("P2"), "ORD-2", 4_000L, "TRY", 8, BnplFundingRail.FAMILY_WALLET, "WAL-1", TODAY, NOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max");

        BnplPurchase purchase = limit.authorizePurchase(
                BnplPurchaseId.of("P3"), "ORD-3", 4_000L, "TRY", 2, BnplFundingRail.FAMILY_WALLET, "WAL-1", TODAY, NOW);
        BnplInstalment due = purchase.getSchedule().getFirst();
        LocalDate dueDate = due.getDueDate();
        Instant retryAt = NOW.plusSeconds(86_400);

        assertThat(due.isDueOnOrBefore(dueDate.minusDays(1), NOW)).isFalse();
        assertThat(due.isDueOnOrBefore(dueDate, NOW)).isTrue();

        due.markCollectionFailed("INSUFFICIENT_FUNDS", 2, retryAt, NOW);
        assertThat(due.getStatus()).isEqualTo(BnplInstalmentStatus.RETRY_PENDING);
        assertThat(due.getRetryAttempt()).isEqualTo(1);
        assertThat(due.isDueOnOrBefore(dueDate, NOW)).isFalse();
        assertThat(due.isDueOnOrBefore(dueDate, retryAt.minusSeconds(1))).isFalse();
        assertThat(due.isDueOnOrBefore(dueDate, retryAt)).isTrue();

        due.markCollectionFailed("INSUFFICIENT_FUNDS", 2, NOW.plusSeconds(172_800), retryAt);
        assertThat(due.getStatus()).isEqualTo(BnplInstalmentStatus.FAILED);
        assertThat(due.getRetryAttempt()).isEqualTo(2);
        assertThat(due.isDueOnOrBefore(dueDate, NOW.plusSeconds(200_000))).isFalse();

        MerchantBnplLimit rehydratedLimit = MerchantBnplLimit.rehydrate(
                limit.getLimitId(), limit.getCustomerRef(), limit.getMerchantId(),
                limit.getApprovedLimitMinorUnits(), limit.getUtilizedMinorUnits(),
                limit.getCurrency(), limit.getMaxInstalments(), limit.getStatus(), limit.getAssignedAt());
        assertThat(rehydratedLimit.getAvailableMinorUnits()).isEqualTo(limit.getAvailableMinorUnits());

        BnplInstalment rehydratedInst = BnplInstalment.rehydrate(
                due.getInstalmentNumber(), due.getDueDate(), due.getAmountMinorUnits(),
                due.getStatus(), due.getRetryAttempt(), due.getCollectionRef(),
                due.getLastFailureReason(), due.getNextRetryAtUtc(), due.getUpdatedAt());
        BnplPurchase rehydratedPurchase = BnplPurchase.rehydrate(
                purchase.getPurchaseId(), purchase.getLimitId(), purchase.getMerchantId(),
                purchase.getOrderId(), purchase.getPrincipalMinorUnits(), purchase.getCurrency(),
                purchase.getInstalmentsCount(), purchase.getFundingRail(), purchase.getFundingRef(),
                purchase.getCreatedAt(), java.util.List.of(rehydratedInst));
        assertThat(rehydratedPurchase.getSchedule()).hasSize(1);
    }

    @Test
    void collectionLedgerLeaseBackoffResetPurchaseRepoAndFundingClearBehaveDeterministically() {
        InMemoryBnplCollectionLedger ledger = new InMemoryBnplCollectionLedger();
        Instant leaseEnd = NOW.plusSeconds(30);

        // Initial claim succeeds; concurrent second claim before lease expiry fails
        assertThat(ledger.tryClaimForCollection("PUR-1", 1, BnplFundingRail.SAVED_CARD, "card-1", 10_000L, leaseEnd, NOW))
                .isTrue();
        assertThat(ledger.tryClaimForCollection("PUR-1", 1, BnplFundingRail.SAVED_CARD, "card-1", 10_000L, leaseEnd, NOW.plusSeconds(5)))
                .isFalse();

        // Expired lease can be re-claimed and marked FAILED retry_pending -> backoff reset -> COLLECTED
        assertThat(ledger.tryClaimForCollection("PUR-1", 1, BnplFundingRail.SAVED_CARD, "card-1", 10_000L, leaseEnd.plusSeconds(30), leaseEnd.plusSeconds(1)))
                .isTrue();
        ledger.markFailed("PUR-1", 1, "CARD_DECLINED", 1, BnplInstalmentStatus.RETRY_PENDING, leaseEnd.plusSeconds(86_400), leaseEnd.plusSeconds(2));
        ledger.resetRetryBackoff("PUR-1", 1, BnplFundingRail.SAVED_CARD, "card-2", leaseEnd.plusSeconds(3));
        assertThat(ledger.tryClaimForCollection("PUR-1", 1, BnplFundingRail.SAVED_CARD, "card-2", 10_000L, leaseEnd.plusSeconds(60), leaseEnd.plusSeconds(4)))
                .isTrue();
        ledger.markCollected("PUR-1", 1, "COL-1", leaseEnd.plusSeconds(5));
        assertThat(ledger.tryClaimForCollection("PUR-1", 1, BnplFundingRail.SAVED_CARD, "card-2", 10_000L, leaseEnd.plusSeconds(90), leaseEnd.plusSeconds(6)))
                .isFalse();

        // Permanent FAILED cannot be reclaimed
        assertThat(ledger.tryClaimForCollection("PUR-2", 1, BnplFundingRail.SAVED_CARD, "card-x", 5_000L, leaseEnd, NOW))
                .isTrue();
        ledger.markFailed("PUR-2", 1, "HARD_DECLINE", 3, BnplInstalmentStatus.FAILED, leaseEnd.plusSeconds(86_400), NOW.plusSeconds(1));
        assertThat(ledger.tryClaimForCollection("PUR-2", 1, BnplFundingRail.SAVED_CARD, "card-y", 5_000L, leaseEnd.plusSeconds(30), leaseEnd.plusSeconds(1)))
                .isFalse();
        ledger.clear();
        assertThat(ledger.tryClaimForCollection("PUR-2", 1, BnplFundingRail.SAVED_CARD, "card-y", 5_000L, leaseEnd.plusSeconds(30), NOW))
                .isTrue();

        // Funding adapter mark & clear decline
        SimulatedInFamilyFundingAdapter funding = new SimulatedInFamilyFundingAdapter();
        funding.markFundingRefDeclined("card-decl");
        assertThatThrownBy(() -> funding.collectInstalment(BnplFundingRail.SAVED_CARD, "card-decl", "P", 1, 1000L, "TRY"))
                .isInstanceOf(BnplFundingCollectionPort.FundingCollectionException.class);
        funding.clearFundingRefDeclined("card-decl");
        assertThat(funding.collectInstalment(BnplFundingRail.SAVED_CARD, "card-decl", "P", 1, 1000L, "TRY"))
                .contains("COL-SAVED_CARD-P-1");

        // Repository lookups
        InMemoryBnplPurchaseRepository repo = new InMemoryBnplPurchaseRepository();
        MerchantBnplLimit lim = MerchantBnplLimit.assign(BnplLimitId.of("LIM-REPO"), "C", "M", 10_000L, "TRY", 6, true, NOW);
        BnplPurchase pur = lim.authorizePurchase(BnplPurchaseId.of("PUR-REPO"), "ORD", 2_000L, "TRY", 2, BnplFundingRail.SAVED_CARD, "c1", TODAY, NOW);
        pur.updateFundingSource(BnplFundingRail.SAVED_CARD, "c2", NOW.plusSeconds(5));
        repo.save(pur);
        assertThat(repo.findById(BnplPurchaseId.of("PUR-REPO"))).isPresent();
        assertThat(repo.findById(null)).isEmpty();
        assertThat(repo.findByLimitId(BnplLimitId.of("LIM-REPO"))).hasSize(1);
        assertThat(repo.findByLimitId(null)).isEmpty();
    }
}
