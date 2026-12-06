package com.loanmanagement.bnpl.domain;

import com.loanmanagement.bnpl.domain.model.BnplFundingRail;
import com.loanmanagement.bnpl.domain.model.BnplInstalment;
import com.loanmanagement.bnpl.domain.model.BnplInstalmentStatus;
import com.loanmanagement.bnpl.domain.model.BnplLimitId;
import com.loanmanagement.bnpl.domain.model.BnplPurchase;
import com.loanmanagement.bnpl.domain.model.BnplPurchaseId;
import com.loanmanagement.bnpl.domain.model.MerchantBnplLimit;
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
}
