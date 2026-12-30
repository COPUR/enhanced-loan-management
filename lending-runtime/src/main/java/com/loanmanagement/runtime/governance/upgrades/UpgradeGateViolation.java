package com.loanmanagement.runtime.governance.upgrades;

import java.util.Objects;

/**
 * Immutable violation record emitted by {@link DependencyUpgradeGateEvaluator}.
 */
public record UpgradeGateViolation(String code, String filePath, String detail) {

    public UpgradeGateViolation {
        Objects.requireNonNull(code, "code must not be null");
        Objects.requireNonNull(filePath, "filePath must not be null");
        Objects.requireNonNull(detail, "detail must not be null");
        if (code.isBlank()) {
            throw new IllegalArgumentException("code must not be blank");
        }
        if (filePath.isBlank()) {
            throw new IllegalArgumentException("filePath must not be blank");
        }
    }
}
