package com.loanmanagement.marketplace.domain.model;

import com.loanmanagement.marketplace.domain.event.LoanOfferExpiredEvent;
import com.loanmanagement.marketplace.domain.event.LoanOfferReceivedEvent;
import com.loanmanagement.marketplace.domain.event.MarketplaceDomainEvent;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public class LoanOfferSession {

    private final LoanRequestId requestId;
    private final String customerRef;
    private final String walletId;
    private final long requestedAmountMinorUnits;
    private final String currency;
    private final int requestedTermMonths;
    private final Instant createdAt;
    private final Instant preLimitExpiresAt;
    private final List<PartnerBankOffer> offers;
    private OfferRequestStatus status;
    private final List<MarketplaceDomainEvent> domainEvents = new ArrayList<>();

    private LoanOfferSession(
            LoanRequestId requestId,
            String customerRef,
            String walletId,
            long requestedAmountMinorUnits,
            String currency,
            int requestedTermMonths,
            Instant createdAt,
            Instant preLimitExpiresAt,
            OfferRequestStatus status,
            List<PartnerBankOffer> rankedOffers) {
        this.requestId = requestId;
        this.customerRef = customerRef;
        this.walletId = walletId;
        this.requestedAmountMinorUnits = requestedAmountMinorUnits;
        this.currency = currency;
        this.requestedTermMonths = requestedTermMonths;
        this.createdAt = createdAt;
        this.preLimitExpiresAt = preLimitExpiresAt;
        this.offers = new ArrayList<>(rankedOffers);
        this.status = Objects.requireNonNull(status, "status must not be null");
    }

    public static LoanOfferSession rehydrate(
            LoanRequestId requestId,
            String customerRef,
            String walletId,
            long requestedAmountMinorUnits,
            String currency,
            int requestedTermMonths,
            Instant createdAt,
            Instant preLimitExpiresAt,
            OfferRequestStatus status,
            List<PartnerBankOffer> offers) {
        return new LoanOfferSession(
                Objects.requireNonNull(requestId, "requestId must not be null"),
                Objects.requireNonNull(customerRef, "customerRef must not be null"),
                Objects.requireNonNull(walletId, "walletId must not be null"),
                requestedAmountMinorUnits,
                Objects.requireNonNull(currency, "currency must not be null"),
                requestedTermMonths,
                Objects.requireNonNull(createdAt, "createdAt must not be null"),
                Objects.requireNonNull(preLimitExpiresAt, "preLimitExpiresAt must not be null"),
                Objects.requireNonNull(status, "status must not be null"),
                Objects.requireNonNull(offers, "offers must not be null"));
    }

    public static LoanOfferSession create(
            LoanRequestId requestId,
            String customerRef,
            String walletId,
            long requestedAmountMinorUnits,
            String currency,
            int requestedTermMonths,
            boolean consentGranted,
            List<PartnerBankOffer> candidateOffers,
            Instant now,
            Duration preLimitTtl) {
        Objects.requireNonNull(requestId, "requestId must not be null");
        if (!consentGranted) {
            throw new IllegalStateException("Consent to query partner lenders is required");
        }
        if (customerRef == null || customerRef.isBlank() || walletId == null || walletId.isBlank()) {
            throw new IllegalArgumentException("customerRef and walletId must not be blank");
        }
        if (candidateOffers == null || candidateOffers.isEmpty()) {
            throw new IllegalStateException("At least one partner bank offer is required");
        }
        Objects.requireNonNull(now, "now must not be null");
        Objects.requireNonNull(preLimitTtl, "preLimitTtl must not be null");

        List<PartnerBankOffer> ranked = candidateOffers.stream()
                .sorted(Comparator
                        .comparingInt((PartnerBankOffer o) -> o.getTaxBreakdown().effectiveAnnualAprBps())
                        .thenComparingLong(o -> o.getTaxBreakdown().totalRepaymentMinorUnits()))
                .toList();

        Instant expiresAt = now.plus(preLimitTtl);
        LoanOfferSession session = new LoanOfferSession(
                requestId,
                customerRef.trim(),
                walletId.trim(),
                requestedAmountMinorUnits,
                currency,
                requestedTermMonths,
                now,
                expiresAt,
                OfferRequestStatus.OPEN,
                ranked);

        for (PartnerBankOffer offer : ranked) {
            session.domainEvents.add(new LoanOfferReceivedEvent(
                    UUID.randomUUID().toString(),
                    now,
                    requestId.getValue(),
                    offer.getOfferId().getValue(),
                    offer.getBankCode().name(),
                    offer.getPrincipalMinorUnits(),
                    offer.getTaxBreakdown().effectiveAnnualAprBps(),
                    offer.getExpiresAt()));
        }
        return session;
    }

    public int expireIfDue(Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        if (status != OfferRequestStatus.OPEN) {
            return 0;
        }
        int expiredCount = 0;
        for (PartnerBankOffer offer : offers) {
            if (offer.expireIfDue(now)) {
                expiredCount++;
                domainEvents.add(new LoanOfferExpiredEvent(
                        UUID.randomUUID().toString(),
                        now,
                        requestId.getValue(),
                        offer.getOfferId().getValue(),
                        offer.getBankCode().name(),
                        now));
            }
        }
        if (!now.isBefore(preLimitExpiresAt) || expiredCount == offers.size()) {
            status = OfferRequestStatus.EXPIRED;
        }
        return expiredCount;
    }

    public PartnerBankOffer acceptOffer(OfferId offerId, boolean humanApproved, Instant now) {
        Objects.requireNonNull(offerId, "offerId must not be null");
        Objects.requireNonNull(now, "now must not be null");
        if (!humanApproved) {
            throw new IllegalStateException("HITL human approval is mandatory before accepting a credit offer");
        }
        expireIfDue(now);
        if (status == OfferRequestStatus.EXPIRED) {
            throw new IllegalStateException("Offer session is EXPIRED: " + requestId.getValue());
        }
        if (status != OfferRequestStatus.OPEN) {
            throw new IllegalStateException("Offer session is not OPEN: " + status);
        }
        PartnerBankOffer target = offers.stream()
                .filter(o -> o.getOfferId().equals(offerId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Offer not found in session: " + offerId.getValue()));

        target.accept(now);
        this.status = OfferRequestStatus.ACCEPTED;
        return target;
    }

    public LoanRequestId getRequestId() {
        return requestId;
    }

    public String getCustomerRef() {
        return customerRef;
    }

    public String getWalletId() {
        return walletId;
    }

    public long getRequestedAmountMinorUnits() {
        return requestedAmountMinorUnits;
    }

    public String getCurrency() {
        return currency;
    }

    public int getRequestedTermMonths() {
        return requestedTermMonths;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getPreLimitExpiresAt() {
        return preLimitExpiresAt;
    }

    public OfferRequestStatus getStatus() {
        return status;
    }

    public List<PartnerBankOffer> getOffers() {
        return Collections.unmodifiableList(offers);
    }

    public List<MarketplaceDomainEvent> getDomainEvents() {
        return Collections.unmodifiableList(domainEvents);
    }

    public void clearDomainEvents() {
        domainEvents.clear();
    }
}
