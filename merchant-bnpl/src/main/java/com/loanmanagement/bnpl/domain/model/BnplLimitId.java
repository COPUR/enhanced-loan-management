package com.loanmanagement.bnpl.domain.model;

import java.util.Objects;
import java.util.UUID;

public final class BnplLimitId {

    private final String value;

    private BnplLimitId(String value) {
        this.value = Objects.requireNonNull(value, "limitId must not be null");
    }

    public static BnplLimitId of(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("BnplLimitId must not be blank");
        }
        return new BnplLimitId(value.trim());
    }

    public static BnplLimitId generate() {
        return new BnplLimitId("BNPL-LIM-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase());
    }

    public String getValue() {
        return value;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof BnplLimitId other)) {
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
