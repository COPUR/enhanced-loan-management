package com.loanmanagement.marketplace.domain.model;

import java.util.Objects;
import java.util.UUID;

public final class LoanRequestId {

    private final String value;

    private LoanRequestId(String value) {
        this.value = Objects.requireNonNull(value, "requestId must not be null");
    }

    public static LoanRequestId of(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("LoanRequestId must not be blank");
        }
        return new LoanRequestId(value.trim());
    }

    public static LoanRequestId generate() {
        return new LoanRequestId("REQ-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase());
    }

    public String getValue() {
        return value;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof LoanRequestId other)) {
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
