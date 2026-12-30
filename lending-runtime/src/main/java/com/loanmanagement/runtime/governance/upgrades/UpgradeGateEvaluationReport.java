package com.loanmanagement.runtime.governance.upgrades;

import java.util.List;
import java.util.Objects;

/**
 * Deterministic workspace evaluation report for ELMS-105 dependency modernization
 * and feature-adoption gate governance.
 */
public record UpgradeGateEvaluationReport(
        boolean passed,
        int javaTargetVersion,
        String springBootVersion,
        String gradleWrapperVersion,
        String testcontainersVersion,
        String openFeignVersion,
        int evaluatedDockerfileCount,
        boolean releaseNotesDiffVerified,
        boolean adoptionDispositionVerified,
        boolean dependabotVisibilityLimitationRecorded,
        List<UpgradeGateViolation> violations,
        String reportSha256
) {

    public UpgradeGateEvaluationReport {
        Objects.requireNonNull(springBootVersion, "springBootVersion must not be null");
        Objects.requireNonNull(gradleWrapperVersion, "gradleWrapperVersion must not be null");
        Objects.requireNonNull(testcontainersVersion, "testcontainersVersion must not be null");
        Objects.requireNonNull(openFeignVersion, "openFeignVersion must not be null");
        violations = List.copyOf(Objects.requireNonNull(violations, "violations"));
        Objects.requireNonNull(reportSha256, "reportSha256 must not be null");
    }
}
