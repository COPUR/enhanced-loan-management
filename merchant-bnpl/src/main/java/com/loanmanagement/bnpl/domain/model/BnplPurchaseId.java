package com.loanmanagement.bnpl.domain.model;

import java.util.Objects;
import java.util.UUID;

public final class BnplPurchaseId {

    private final String value;

    private BnplPurchaseId(String value) {
        this.value = Objects.requireNonNull(value, "purchaseId must not be null");
    }

    public static BnplPurchaseId of(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("BnplPurchaseId must not be blank");
        }
        return new BnplPurchaseId(value.trim());
    }

    public static BnplPurchaseId generate() {
        return new BnplPurchaseId("BNPL-PUR-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase());
    }

    public String getValue() {
        return value;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof BnplPurchaseId other)) {
            return false;
        }
        return Objects.equals(value, other.value);
    }

    @Override
    public int hashCode() {
        return Objects.hash(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
