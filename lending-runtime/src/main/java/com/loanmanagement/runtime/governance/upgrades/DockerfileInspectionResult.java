package com.loanmanagement.runtime.governance.upgrades;

import java.util.List;
import java.util.Objects;

/**
 * Per-Dockerfile Java 25 LTS and SHA-256 digest inspection result.
 */
public record DockerfileInspectionResult(
        String relativePath,
        boolean compliant,
        List<String> externalBaseImages,
        List<UpgradeGateViolation> violations
) {

    public DockerfileInspectionResult {
        Objects.requireNonNull(relativePath, "relativePath must not be null");
        externalBaseImages = List.copyOf(Objects.requireNonNull(externalBaseImages, "externalBaseImages"));
        violations = List.copyOf(Objects.requireNonNull(violations, "violations"));
    }
}
