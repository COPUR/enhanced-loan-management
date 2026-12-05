package com.loanmanagement.marketplace.domain.model;

import java.util.Objects;
import java.util.UUID;

public final class OfferId {

    private final String value;

    private OfferId(String value) {
        this.value = Objects.requireNonNull(value, "offerId must not be null");
    }

    public static OfferId of(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("OfferId must not be blank");
        }
        return new OfferId(value.trim());
    }

    public static OfferId generate(BankCode bankCode) {
        return new OfferId("OFR-" + bankCode.name() + "-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase());
    }

    public String getValue() {
        return value;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof OfferId other)) {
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
