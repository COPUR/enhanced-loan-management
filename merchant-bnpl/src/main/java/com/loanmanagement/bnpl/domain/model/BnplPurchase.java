package com.loanmanagement.bnpl.domain.model;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

public class BnplPurchase {

    private final BnplPurchaseId purchaseId;
    private final BnplLimitId limitId;
    private final String merchantId;
    private final String orderId;
    private final long principalMinorUnits;
    private final String currency;
    private final int instalmentsCount;
    private final BnplFundingRail fundingRail;
    private final String fundingRef;
    private final Instant createdAt;
    private final List<BnplInstalment> schedule;

    private BnplPurchase(
            BnplPurchaseId purchaseId,
            BnplLimitId limitId,
            String merchantId,
            String orderId,
            long principalMinorUnits,
            String currency,
            int instalmentsCount,
            BnplFundingRail fundingRail,
            String fundingRef,
            Instant createdAt,
            List<BnplInstalment> schedule) {
        this.purchaseId = purchaseId;
        this.limitId = limitId;
        this.merchantId = merchantId;
        this.orderId = orderId;
        this.principalMinorUnits = principalMinorUnits;
        this.currency = currency;
        this.instalmentsCount = instalmentsCount;
        this.fundingRail = fundingRail;
        this.fundingRef = fundingRef;
        this.createdAt = createdAt;
        this.schedule = List.copyOf(schedule);
    }

    public static BnplPurchase create(
            BnplPurchaseId purchaseId,
            BnplLimitId limitId,
            String merchantId,
            String orderId,
            long principalMinorUnits,
            String currency,
            int instalmentsCount,
            BnplFundingRail fundingRail,
            String fundingRef,
            LocalDate purchaseDate,
            Instant now) {
        Objects.requireNonNull(purchaseId, "purchaseId must not be null");
        Objects.requireNonNull(limitId, "limitId must not be null");
        Objects.requireNonNull(fundingRail, "fundingRail must not be null");
        Objects.requireNonNull(purchaseDate, "purchaseDate must not be null");
        Objects.requireNonNull(now, "now must not be null");
        if (orderId == null || orderId.isBlank() || fundingRef == null || fundingRef.isBlank()) {
            throw new IllegalArgumentException("orderId and fundingRef must not be blank");
        }

        long base = principalMinorUnits / instalmentsCount;
        long remainder = principalMinorUnits % instalmentsCount;
        List<BnplInstalment> instalments = new ArrayList<>(instalmentsCount);
        for (int i = 1; i <= instalmentsCount; i++) {
            long amount = base + (i <= remainder ? 1L : 0L);
            instalments.add(new BnplInstalment(i, purchaseDate.plusMonths(i), amount, now));
        }
        return new BnplPurchase(
                purchaseId,
                limitId,
                merchantId,
                orderId.trim(),
                principalMinorUnits,
                currency,
                instalmentsCount,
                fundingRail,
                fundingRef.trim(),
                now,
                instalments);
    }

    public BnplPurchaseId getPurchaseId() {
        return purchaseId;
    }

    public BnplLimitId getLimitId() {
        return limitId;
    }

    public String getMerchantId() {
        return merchantId;
    }

    public String getOrderId() {
        return orderId;
    }

    public long getPrincipalMinorUnits() {
        return principalMinorUnits;
    }

    public String getCurrency() {
        return currency;
    }

    public int getInstalmentsCount() {
        return instalmentsCount;
    }

    public BnplFundingRail getFundingRail() {
        return fundingRail;
    }

    public String getFundingRef() {
        return fundingRef;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public List<BnplInstalment> getSchedule() {
        return Collections.unmodifiableList(schedule);
    }
}
