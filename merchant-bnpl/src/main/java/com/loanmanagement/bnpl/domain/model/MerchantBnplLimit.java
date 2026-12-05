package com.loanmanagement.bnpl.domain.model;

import com.loanmanagement.bnpl.domain.event.BnplDomainEvent;
import com.loanmanagement.bnpl.domain.event.BnplLimitAssignedEvent;
import com.loanmanagement.bnpl.domain.event.BnplPurchaseCreatedEvent;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public class MerchantBnplLimit {

    public static final int HARD_MAX_INSTALMENTS = 12;

    private final BnplLimitId limitId;
    private final String customerRef;
    private final String merchantId;
    private final long approvedLimitMinorUnits;
    private final String currency;
    private final int maxInstalments;
    private final BnplLimitStatus status;
    private final Instant assignedAt;
    private long utilizedMinorUnits;
    private final List<BnplDomainEvent> domainEvents = new ArrayList<>();

    private MerchantBnplLimit(
            BnplLimitId limitId,
            String customerRef,
            String merchantId,
            long approvedLimitMinorUnits,
            String currency,
            int maxInstalments,
            BnplLimitStatus status,
            Instant assignedAt,
            long utilizedMinorUnits) {
        this.limitId = limitId;
        this.customerRef = customerRef;
        this.merchantId = merchantId;
        this.approvedLimitMinorUnits = approvedLimitMinorUnits;
        this.currency = currency;
        this.maxInstalments = maxInstalments;
        this.status = status;
        this.assignedAt = assignedAt;
        this.utilizedMinorUnits = utilizedMinorUnits;
    }

    public static MerchantBnplLimit rehydrate(
            BnplLimitId limitId,
            String customerRef,
            String merchantId,
            long approvedLimitMinorUnits,
            long utilizedMinorUnits,
            String currency,
            int maxInstalments,
            BnplLimitStatus status,
            Instant assignedAt) {
        return new MerchantBnplLimit(
                Objects.requireNonNull(limitId, "limitId must not be null"),
                Objects.requireNonNull(customerRef, "customerRef must not be null"),
                Objects.requireNonNull(merchantId, "merchantId must not be null"),
                approvedLimitMinorUnits,
                Objects.requireNonNull(currency, "currency must not be null"),
                maxInstalments,
                Objects.requireNonNull(status, "status must not be null"),
                Objects.requireNonNull(assignedAt, "assignedAt must not be null"),
                utilizedMinorUnits);
    }

    public static MerchantBnplLimit assign(
            BnplLimitId limitId,
            String customerRef,
            String merchantId,
            long approvedLimitMinorUnits,
            String currency,
            int maxInstalments,
            boolean consentGranted,
            Instant now) {
        Objects.requireNonNull(limitId, "limitId must not be null");
        Objects.requireNonNull(now, "now must not be null");
        if (!consentGranted) {
            throw new IllegalStateException("Consent is required to assign a merchant BNPL limit");
        }
        if (customerRef == null || customerRef.isBlank() || merchantId == null || merchantId.isBlank()) {
            throw new IllegalArgumentException("customerRef and merchantId must not be blank");
        }
        if (approvedLimitMinorUnits <= 0) {
            throw new IllegalArgumentException("approvedLimitMinorUnits must be positive");
        }
        if (maxInstalments < 2 || maxInstalments > HARD_MAX_INSTALMENTS) {
            throw new IllegalArgumentException("maxInstalments must be between 2 and 12");
        }
        if (currency == null || currency.isBlank()) {
            throw new IllegalArgumentException("currency must not be blank");
        }

        MerchantBnplLimit limit = new MerchantBnplLimit(
                limitId,
                customerRef.trim(),
                merchantId.trim(),
                approvedLimitMinorUnits,
                currency.trim().toUpperCase(),
                maxInstalments,
                BnplLimitStatus.ACTIVE,
                now,
                0L);
        limit.domainEvents.add(new BnplLimitAssignedEvent(
                UUID.randomUUID().toString(),
                now,
                limitId.getValue(),
                limit.customerRef,
                limit.merchantId,
                approvedLimitMinorUnits,
                limit.currency,
                maxInstalments));
        return limit;
    }

    public BnplPurchase authorizePurchase(
            BnplPurchaseId purchaseId,
            String orderId,
            long amountMinorUnits,
            String requestCurrency,
            int instalmentsCount,
            BnplFundingRail fundingRail,
            String fundingRef,
            LocalDate purchaseDate,
            Instant now) {
        if (status != BnplLimitStatus.ACTIVE) {
            throw new IllegalStateException("BNPL limit is not ACTIVE: " + status);
        }
        if (!this.currency.equals(requestCurrency)) {
            throw new IllegalArgumentException("Currency mismatch: limit=" + this.currency + ", request=" + requestCurrency);
        }
        if (amountMinorUnits <= 0) {
            throw new IllegalArgumentException("Purchase amount must be positive");
        }
        if (instalmentsCount < 2 || instalmentsCount > this.maxInstalments) {
            throw new IllegalArgumentException(
                    "instalmentsCount must be between 2 and limit maxInstalments (" + this.maxInstalments + ")");
        }
        if (amountMinorUnits > getAvailableMinorUnits()) {
            throw new IllegalStateException(
                    "Insufficient available BNPL limit; requested=" + amountMinorUnits
                            + ", available=" + getAvailableMinorUnits());
        }

        this.utilizedMinorUnits = Math.addExact(this.utilizedMinorUnits, amountMinorUnits);
        BnplPurchase purchase = BnplPurchase.create(
                purchaseId,
                limitId,
                merchantId,
                orderId,
                amountMinorUnits,
                currency,
                instalmentsCount,
                fundingRail,
                fundingRef,
                purchaseDate,
                now);
        domainEvents.add(new BnplPurchaseCreatedEvent(
                UUID.randomUUID().toString(),
                now,
                purchaseId.getValue(),
                limitId.getValue(),
                purchase.getOrderId(),
                merchantId,
                amountMinorUnits,
                currency,
                instalmentsCount,
                fundingRail));
        return purchase;
    }

    public void releaseUtilized(long amountMinorUnits) {
        if (amountMinorUnits <= 0) {
            throw new IllegalArgumentException("Released amount must be positive");
        }
        this.utilizedMinorUnits = Math.max(0L, this.utilizedMinorUnits - amountMinorUnits);
    }

    public BnplLimitId getLimitId() {
        return limitId;
    }

    public String getCustomerRef() {
        return customerRef;
    }

    public String getMerchantId() {
        return merchantId;
    }

    public long getApprovedLimitMinorUnits() {
        return approvedLimitMinorUnits;
    }

    public long getUtilizedMinorUnits() {
        return utilizedMinorUnits;
    }

    public long getAvailableMinorUnits() {
        return approvedLimitMinorUnits - utilizedMinorUnits;
    }

    public String getCurrency() {
        return currency;
    }

    public int getMaxInstalments() {
        return maxInstalments;
    }

    public BnplLimitStatus getStatus() {
        return status;
    }

    public Instant getAssignedAt() {
        return assignedAt;
    }

    public List<BnplDomainEvent> getDomainEvents() {
        return Collections.unmodifiableList(domainEvents);
    }

    public void clearDomainEvents() {
        domainEvents.clear();
    }
}
