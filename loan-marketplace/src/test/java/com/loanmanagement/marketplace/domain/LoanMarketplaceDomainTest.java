package com.loanmanagement.marketplace.domain;

import com.loanmanagement.marketplace.domain.event.MarketplaceDomainEvent;
import com.loanmanagement.marketplace.domain.model.BankCode;
import com.loanmanagement.marketplace.domain.model.DisbursementStatus;
import com.loanmanagement.marketplace.domain.model.LoanDisbursement;
import com.loanmanagement.marketplace.domain.model.LoanOfferSession;
import com.loanmanagement.marketplace.domain.model.LoanRequestId;
import com.loanmanagement.marketplace.domain.model.OfferId;
import com.loanmanagement.marketplace.domain.model.OfferRequestStatus;
import com.loanmanagement.marketplace.domain.model.OfferStatus;
import com.loanmanagement.marketplace.domain.model.PartnerBankOffer;
import com.loanmanagement.marketplace.domain.model.TurkishTaxBreakdown;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LoanMarketplaceDomainTest {

    private static final Instant NOW = Instant.parse("2026-12-05T08:00:00Z");

    @Test
    void calculatesTurkishBsmvKkdfAndRanksOffersByEffectiveAprWithFifteenDayExpiry() {
        TurkishTaxBreakdown lowApr = TurkishTaxBreakdown.calculate(1_000_000L, 12, 3_600, 1_500, 1_500);
        TurkishTaxBreakdown highApr = TurkishTaxBreakdown.calculate(1_000_000L, 12, 4_800, 1_500, 1_500);

        assertThat(lowApr.bsmvMinorUnits()).isPositive();
        assertThat(lowApr.kkdfMinorUnits()).isPositive();
        assertThat(lowApr.effectiveAnnualAprBps()).isGreaterThan(3_600);
        assertThat(lowApr.totalRepaymentMinorUnits())
                .isEqualTo(1_000_000L + lowApr.totalInterestMinorUnits() + lowApr.bsmvMinorUnits() + lowApr.kkdfMinorUnits());
        assertThat(lowApr.monthlyInstallmentMinorUnits() * 12L).isGreaterThanOrEqualTo(lowApr.totalRepaymentMinorUnits());

        PartnerBankOffer expensive = new PartnerBankOffer(
                OfferId.of("OFR-B"), BankCode.ISBANK, "Isbank", 1_000_000L, "TRY", 12, 4_800, highApr,
                NOW.plus(Duration.ofDays(15)));
        PartnerBankOffer cheaper = new PartnerBankOffer(
                OfferId.of("OFR-A"), BankCode.GARANTI, "Garanti BBVA", 1_000_000L, "TRY", 12, 3_600, lowApr,
                NOW.plus(Duration.ofDays(15)));

        LoanOfferSession session = LoanOfferSession.create(
                LoanRequestId.of("REQ-001"),
                "CUST-001",
                "WAL-001",
                1_000_000L,
                "TRY",
                12,
                true,
                List.of(expensive, cheaper),
                NOW,
                Duration.ofDays(15));

        assertThat(session.getStatus()).isEqualTo(OfferRequestStatus.OPEN);
        assertThat(session.getOffers()).extracting(o -> o.getOfferId().getValue())
                .containsExactly("OFR-A", "OFR-B");
        assertThat(session.getPreLimitExpiresAt()).isEqualTo(NOW.plus(Duration.ofDays(15)));
        assertThat(session.getDomainEvents()).hasSize(2)
                .allSatisfy(ev -> assertThat(ev.eventType()).isEqualTo("evt.ln.offer.received.v1"));
    }

    @Test
    void rejectsMissingConsentAndExpiresAfterFifteenDayPreLimit() {
        TurkishTaxBreakdown tax = TurkishTaxBreakdown.calculate(500_000L, 6, 3_600, 1_500, 1_500);
        PartnerBankOffer offer = new PartnerBankOffer(
                OfferId.of("OFR-1"), BankCode.YAPI_KREDI, "Yapi Kredi", 500_000L, "TRY", 6, 3_600, tax,
                NOW.plus(Duration.ofDays(15)));

        assertThatThrownBy(() -> LoanOfferSession.create(
                LoanRequestId.of("REQ-NOCONSENT"),
                "CUST-1",
                "WAL-1",
                500_000L,
                "TRY",
                6,
                false,
                List.of(offer),
                NOW,
                Duration.ofDays(15)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Consent");

        LoanOfferSession session = LoanOfferSession.create(
                LoanRequestId.of("REQ-EXP"),
                "CUST-1",
                "WAL-1",
                500_000L,
                "TRY",
                6,
                true,
                List.of(offer),
                NOW,
                Duration.ofDays(15));
        session.clearDomainEvents();

        Instant afterFifteenDays = NOW.plus(Duration.ofDays(15)).plusSeconds(1);
        int expiredCount = session.expireIfDue(afterFifteenDays);

        assertThat(expiredCount).isEqualTo(1);
        assertThat(session.getStatus()).isEqualTo(OfferRequestStatus.EXPIRED);
        assertThat(session.getOffers().getFirst().getStatus()).isEqualTo(OfferStatus.EXPIRED);
        assertThat(session.getDomainEvents())
                .extracting(MarketplaceDomainEvent::eventType)
                .containsExactly("evt.ln.offer.expired.v1");

        assertThatThrownBy(() -> session.acceptOffer(OfferId.of("OFR-1"), true, afterFifteenDays))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("EXPIRED");
    }

    @Test
    void enforcesHumanApprovalBeforeAcceptingOfferAndTracksDisbursementCompensation() {
        TurkishTaxBreakdown tax = TurkishTaxBreakdown.calculate(500_000L, 6, 3_600, 1_500, 1_500);
        PartnerBankOffer offer = new PartnerBankOffer(
                OfferId.of("OFR-HITL"), BankCode.GARANTI, "Garanti BBVA", 500_000L, "TRY", 6, 3_600, tax,
                NOW.plus(Duration.ofDays(15)));

        LoanOfferSession session = LoanOfferSession.create(
                LoanRequestId.of("REQ-HITL"),
                "CUST-2",
                "WAL-2",
                500_000L,
                "TRY",
                6,
                true,
                List.of(offer),
                NOW,
                Duration.ofDays(15));

        assertThatThrownBy(() -> session.acceptOffer(OfferId.of("OFR-HITL"), false, NOW.plusSeconds(10)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HITL");

        PartnerBankOffer accepted = session.acceptOffer(OfferId.of("OFR-HITL"), true, NOW.plusSeconds(20));
        assertThat(accepted.getStatus()).isEqualTo(OfferStatus.ACCEPTED);
        assertThat(session.getStatus()).isEqualTo(OfferRequestStatus.ACCEPTED);

        LoanDisbursement disbursement = LoanDisbursement.disbursed(
                "DISB-001", session.getRequestId(), accepted.getOfferId(), accepted.getBankCode(),
                "WAL-2", 500_000L, "TRY", "BNK-CH-99", NOW.plusSeconds(25));
        assertThat(disbursement.getStatus()).isEqualTo(DisbursementStatus.DISBURSED_TO_WALLET);

        disbursement.markCompensated("COMP-REF-99", NOW.plusSeconds(30));
        assertThat(disbursement.getStatus()).isEqualTo(DisbursementStatus.COMPENSATED_RETURNED_TO_LENDER);
        assertThat(disbursement.getCompensationRef()).isEqualTo("COMP-REF-99");

        PartnerBankOffer rehydratedOffer = PartnerBankOffer.rehydrate(
                accepted.getOfferId(), accepted.getBankCode(), accepted.getBankName(),
                accepted.getPrincipalMinorUnits(), accepted.getCurrency(), accepted.getTermMonths(),
                accepted.getNominalAnnualRateBps(), accepted.getTaxBreakdown(), accepted.getExpiresAt(),
                OfferStatus.ACCEPTED);
        LoanOfferSession rehydratedSession = LoanOfferSession.rehydrate(
                session.getRequestId(), session.getCustomerRef(), session.getWalletId(),
                session.getRequestedAmountMinorUnits(), session.getCurrency(), session.getRequestedTermMonths(),
                session.getCreatedAt(), session.getPreLimitExpiresAt(), OfferRequestStatus.ACCEPTED,
                List.of(rehydratedOffer));
        LoanDisbursement rehydratedDisbursement = LoanDisbursement.rehydrate(
                disbursement.getDisbursementId(), disbursement.getRequestId(), disbursement.getOfferId(),
                disbursement.getBankCode(), disbursement.getWalletId(), disbursement.getAmountMinorUnits(),
                disbursement.getCurrency(), disbursement.getBankChannelRef(), disbursement.getStatus(),
                disbursement.getCompensationRef(), disbursement.getOccurredAt());
        assertThat(rehydratedSession.getDomainEvents()).isEmpty();
        assertThat(rehydratedSession.getOffers()).hasSize(1);
        assertThat(rehydratedDisbursement.getCompensationRef()).isEqualTo("COMP-REF-99");
    }
}
