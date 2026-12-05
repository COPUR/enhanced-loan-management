package com.loanmanagement.dashboard.domain.model;

import java.util.Objects;

public record AuthenticatedCaller(String subject, String tenantId) {
    public static final String DEFAULT_TENANT = "tenant-lend-uae";

    public AuthenticatedCaller {
        Objects.requireNonNull(subject, "subject must not be null");
        if (subject.isBlank()) {
            throw new IllegalArgumentException("subject must not be blank");
        }
        Objects.requireNonNull(tenantId, "tenantId must not be null");
        if (tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
    }
}
