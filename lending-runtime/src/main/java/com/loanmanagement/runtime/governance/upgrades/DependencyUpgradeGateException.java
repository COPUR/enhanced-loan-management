package com.loanmanagement.runtime.governance.upgrades;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Fail-closed governance exception raised when a workspace violates ELMS-105
 * Java 25 LTS, dependency target, digest-pinning, or feature-adoption gate rules.
 */
public final class DependencyUpgradeGateException extends RuntimeException {

    private final transient List<UpgradeGateViolation> violations;

    public DependencyUpgradeGateException(List<UpgradeGateViolation> violations) {
        super(formatMessage(violations));
        this.violations = List.copyOf(Objects.requireNonNull(violations, "violations"));
    }

    public List<UpgradeGateViolation> violations() {
        return violations;
    }

    private static String formatMessage(List<UpgradeGateViolation> violations) {
        Objects.requireNonNull(violations, "violations");
        String summary = violations.stream()
                .map(v -> v.code() + "@" + v.filePath())
                .collect(Collectors.joining(", "));
        return "ELMS-105 dependency upgrade & feature-adoption gate failed closed: [" + summary + "]";
    }
}
