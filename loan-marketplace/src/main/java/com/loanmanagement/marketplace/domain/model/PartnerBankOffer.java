package com.loanmanagement.marketplace.domain.model;

import java.time.Instant;
import java.util.Objects;

public class PartnerBankOffer {

    private final OfferId offerId;
    private final BankCode bankCode;
    private final String bankName;
    private final long principalMinorUnits;
    private final String currency;
    private final int termMonths;
    private final int nominalAnnualRateBps;
    private final TurkishTaxBreakdown taxBreakdown;
    private final Instant expiresAt;
    private OfferStatus status;

    public PartnerBankOffer(
            OfferId offerId,
            BankCode bankCode,
            String bankName,
            long principalMinorUnits,
            String currency,
            int termMonths,
            int nominalAnnualRateBps,
            TurkishTaxBreakdown taxBreakdown,
            Instant expiresAt) {
        this(offerId, bankCode, bankName, principalMinorUnits, currency, termMonths,
                nominalAnnualRateBps, taxBreakdown, expiresAt, OfferStatus.ACTIVE);
    }

    private PartnerBankOffer(
            OfferId offerId,
            BankCode bankCode,
            String bankName,
            long principalMinorUnits,
            String currency,
            int termMonths,
            int nominalAnnualRateBps,
            TurkishTaxBreakdown taxBreakdown,
            Instant expiresAt,
            OfferStatus status) {
        this.offerId = Objects.requireNonNull(offerId, "offerId must not be null");
        this.bankCode = Objects.requireNonNull(bankCode, "bankCode must not be null");
        this.bankName = Objects.requireNonNull(bankName, "bankName must not be null");
        this.principalMinorUnits = principalMinorUnits;
        this.currency = Objects.requireNonNull(currency, "currency must not be null");
        this.termMonths = termMonths;
        this.nominalAnnualRateBps = nominalAnnualRateBps;
        this.taxBreakdown = Objects.requireNonNull(taxBreakdown, "taxBreakdown must not be null");
        this.expiresAt = Objects.requireNonNull(expiresAt, "expiresAt must not be null");
        this.status = Objects.requireNonNull(status, "status must not be null");
    }

    public static PartnerBankOffer rehydrate(
            OfferId offerId,
            BankCode bankCode,
            String bankName,
            long principalMinorUnits,
            String currency,
            int termMonths,
            int nominalAnnualRateBps,
            TurkishTaxBreakdown taxBreakdown,
            Instant expiresAt,
            OfferStatus status) {
        return new PartnerBankOffer(
                offerId, bankCode, bankName, principalMinorUnits, currency, termMonths,
                nominalAnnualRateBps, taxBreakdown, expiresAt, status);
    }

    public boolean isExpiredAt(Instant now) {
        return !now.isBefore(expiresAt);
    }

    public boolean expireIfDue(Instant now) {
        if (this.status == OfferStatus.ACTIVE && isExpiredAt(now)) {
            this.status = OfferStatus.EXPIRED;
            return true;
        }
        return false;
    }

    public void accept(Instant now) {
        if (this.status == OfferStatus.EXPIRED || isExpiredAt(now)) {
            this.status = OfferStatus.EXPIRED;
            throw new IllegalStateException("Offer is EXPIRED: " + offerId.getValue());
        }
        if (this.status != OfferStatus.ACTIVE) {
            throw new IllegalStateException("Offer is not ACTIVE: " + offerId.getValue());
        }
        this.status = OfferStatus.ACCEPTED;
    }

    public OfferId getOfferId() {
        return offerId;
    }

    public BankCode getBankCode() {
        return bankCode;
    }

    public String getBankName() {
        return bankName;
    }

    public long getPrincipalMinorUnits() {
        return principalMinorUnits;
    }

    public String getCurrency() {
        return currency;
    }

    public int getTermMonths() {
        return termMonths;
    }

    public int getNominalAnnualRateBps() {
        return nominalAnnualRateBps;
    }

    public TurkishTaxBreakdown getTaxBreakdown() {
        return taxBreakdown;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public OfferStatus getStatus() {
        return status;
    }
}
