package com.loanmanagement.runtime.governance.upgrades;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Edge and branch coverage tests for {@link DependencyUpgradeGateEvaluator},
 * {@link UpgradeGateViolation}, and {@link DependencyUpgradeGateException}.
 */
class DependencyUpgradeGateEvaluatorEdgeTest {

    @Test
    void violationRecordValidatesNonBlankInputs() {
        assertThatThrownBy(() -> new UpgradeGateViolation(" ", "build.gradle", "detail"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new UpgradeGateViolation("CODE", " ", "detail"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nonExistentWorkspaceDirectoryThrowsIllegalArgumentException(@TempDir Path tempDir) {
        DependencyUpgradeGateEvaluator evaluator = new DependencyUpgradeGateEvaluator();
        Path missing = tempDir.resolve("does-not-exist");

        assertThatThrownBy(() -> evaluator.evaluateWorkspace(missing))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not exist");
    }

    @Test
    void emptyWorkspaceReportsAllMissingFilesAndFailsClosed(@TempDir Path tempDir) {
        DependencyUpgradeGateEvaluator evaluator = new DependencyUpgradeGateEvaluator();

        UpgradeGateEvaluationReport report = evaluator.evaluateWorkspace(tempDir);

        assertThat(report.passed()).isFalse();
        assertThat(report.violations())
                .extracting(UpgradeGateViolation::code)
                .contains(
                        "MISSING_BUILD_GRADLE",
                        "MISSING_GRADLE_WRAPPER",
                        "MISSING_MODULE_BUILD_FILE",
                        "MISSING_REQUIRED_GATES_WORKFLOW",
                        "NO_DOCKERFILES_FOUND",
                        "MISSING_FEATURE_ADOPTION_REPORT"
                );
        assertThatThrownBy(() -> evaluator.enforceWorkspaceOrThrow(tempDir))
                .isInstanceOf(DependencyUpgradeGateException.class)
                .satisfies(ex -> assertThat(((DependencyUpgradeGateException) ex).violations()).isNotEmpty());
    }

    @Test
    void detectsOutdatedVersionsUnsupportedJavaCiDriftAndDockerLegacyOrJava26Images(@TempDir Path tempDir)
            throws IOException {
        Files.createDirectories(tempDir.resolve("gradle/wrapper"));
        Files.createDirectories(tempDir.resolve("lend-acceptance-tests"));
        Files.createDirectories(tempDir.resolve("lending-runtime"));
        Files.createDirectories(tempDir.resolve(".github/workflows"));
        Files.createDirectories(tempDir.resolve("docs/audit"));

        Files.writeString(
                tempDir.resolve("build.gradle"),
                """
                plugins {
                    id 'org.springframework.boot' version '3.4.3'
                }
                sourceCompatibility = '17'
                dependencies {
                    implementation 'org.springframework.cloud:spring-cloud-starter-openfeign:4.1.4'
                }
                """,
                StandardCharsets.UTF_8
        );
        Files.writeString(
                tempDir.resolve("build-simple.gradle"),
                "plugins { id 'java' }\n",
                StandardCharsets.UTF_8
        );
        Files.writeString(
                tempDir.resolve("gradle/wrapper/gradle-wrapper.properties"),
                "distributionUrl=https\\://services.gradle.org/distributions/gradle-8.14.2-bin.zip\n",
                StandardCharsets.UTF_8
        );
        Files.writeString(
                tempDir.resolve("lend-acceptance-tests/build.gradle"),
                "dependencies { testImplementation 'org.testcontainers:junit-jupiter:1.20.5' }\n",
                StandardCharsets.UTF_8
        );
        Files.writeString(
                tempDir.resolve("lending-runtime/build.gradle"),
                "dependencies { }\n",
                StandardCharsets.UTF_8
        );
        Files.writeString(
                tempDir.resolve(".github/workflows/required-gates.yml"),
                "java-version: '21'\njava-version: '26'\n",
                StandardCharsets.UTF_8
        );
        Files.writeString(
                tempDir.resolve("Dockerfile"),
                """
                # comment
                FROM eclipse-temurin:21-jre-alpine AS base
                FROM base AS child
                FROM eclipse-temurin:26-jre-alpine@sha256:0000000000000000000000000000000000000000000000000000000000000000
                """,
                StandardCharsets.UTF_8
        );
        Files.writeString(
                tempDir.resolve("Dockerfile.empty"),
                "# comment only\n",
                StandardCharsets.UTF_8
        );
        Files.writeString(
                tempDir.resolve("docs/audit/ELMS-105-DEPENDENCY-UPGRADE-FEATURE-ADOPTION-REPORT.md"),
                """
                # Partial Report
                Breaking changes, deprecations, removed APIs, new features for Java 21 -> 25,
                Spring Boot 3.5.16, Gradle 9.9.4, Testcontainers 1.21.4, OpenFeign 4.3.3, Docker,
                used in build.gradle.
                No-adoption record mapped to UC-ELMS-03 and ELMS-FS-DEP-01.
                """,
                StandardCharsets.UTF_8
        );

        DependencyUpgradeGateEvaluator evaluator = new DependencyUpgradeGateEvaluator();
        UpgradeGateEvaluationReport report = evaluator.evaluateWorkspace(tempDir);

        assertThat(report.passed()).isFalse();
        assertThat(report.violations())
                .extracting(UpgradeGateViolation::code)
                .contains(
                        "UNSUPPORTED_JAVA_TARGET",
                        "OUTDATED_SPRING_BOOT_VERSION",
                        "MISSING_JAVA_TARGET",
                        "OUTDATED_OPENFEIGN_VERSION",
                        "OUTDATED_GRADLE_WRAPPER",
                        "OUTDATED_TESTCONTAINERS_VERSION",
                        "MISSING_TESTCONTAINERS_PIN",
                        "CI_WORKFLOW_LEGACY_JAVA",
                        "JAVA_26_FORBIDDEN",
                        "DOCKER_LEGACY_JAVA_21_IMAGE",
                        "UNPINNED_DOCKER_IMAGE",
                        "EMPTY_DOCKERFILE_STAGES",
                        "MISSING_DEPENDABOT_LIMITATION_NOTE"
                );
    }

    @Test
    void enforceWorkspaceOrThrowReturnsReportOnCompliantRepository() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        Path root = cwd;
        for (Path p = cwd; p != null; p = p.getParent()) {
            if (Files.isRegularFile(p.resolve("settings.gradle"))
                    && Files.isDirectory(p.resolve("lending-runtime"))) {
                root = p;
                break;
            }
        }
        DependencyUpgradeGateEvaluator evaluator = new DependencyUpgradeGateEvaluator();

        UpgradeGateEvaluationReport report = evaluator.enforceWorkspaceOrThrow(root);
        List<DockerfileInspectionResult> dockerfiles = evaluator.inspectDockerfiles(root);

        assertThat(report.passed()).isTrue();
        assertThat(dockerfiles).isNotEmpty();
    }
}
