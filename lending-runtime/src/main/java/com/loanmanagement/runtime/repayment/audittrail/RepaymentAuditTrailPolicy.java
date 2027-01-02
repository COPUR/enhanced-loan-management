package com.loanmanagement.runtime.repayment.audittrail;

import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Externalizable Twelve-Factor policy governing ELMS-200 repayment reconciliation audit trail
 * retention locking, key/correlation bounds, and permitted actor roles.
 */
public record RepaymentAuditTrailPolicy(
        int retentionDays,
        int maxIdempotencyKeyLength,
        int maxCorrelationIdLength,
        Set<String> allowedActorRoles
) {

    public static final int DEFAULT_RETENTION_DAYS = 2555;
    public static final int DEFAULT_MAX_KEY_LENGTH = 128;
    public static final int DEFAULT_MAX_CORRELATION_LENGTH = 128;
    public static final Set<String> DEFAULT_ALLOWED_ROLES = Set.of(
            "owner",
            "servicing-operator",
            "compliance-auditor",
            "reconciliation-worker"
    );

    public RepaymentAuditTrailPolicy {
        if (retentionDays < 1 || retentionDays > 36500) {
            throw new IllegalArgumentException("retentionDays must be between 1 and 36500");
        }
        if (maxIdempotencyKeyLength < 16 || maxIdempotencyKeyLength > 256) {
            throw new IllegalArgumentException("maxIdempotencyKeyLength must be between 16 and 256");
        }
        if (maxCorrelationIdLength < 16 || maxCorrelationIdLength > 256) {
            throw new IllegalArgumentException("maxCorrelationIdLength must be between 16 and 256");
        }
        Objects.requireNonNull(allowedActorRoles, "allowedActorRoles must not be null");
        if (allowedActorRoles.isEmpty()) {
            throw new IllegalArgumentException("allowedActorRoles must not be empty");
        }
        Set<String> normalized = allowedActorRoles.stream()
                .map(role -> {
                    if (role == null || role.isBlank()) {
                        throw new IllegalArgumentException("allowedActorRoles must not contain blank entries");
                    }
                    return role.trim();
                })
                .collect(Collectors.toUnmodifiableSet());
        allowedActorRoles = normalized;
    }

    public static RepaymentAuditTrailPolicy defaults() {
        return new RepaymentAuditTrailPolicy(
                DEFAULT_RETENTION_DAYS,
                DEFAULT_MAX_KEY_LENGTH,
                DEFAULT_MAX_CORRELATION_LENGTH,
                DEFAULT_ALLOWED_ROLES
        );
    }

    public boolean isActorRoleAllowed(String actorRole) {
        return actorRole != null && allowedActorRoles.contains(actorRole.trim());
    }
}
