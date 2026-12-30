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
 * Locked red-first TDD suite for ELMS-105:
 * Dependency Upgrades, Java 25 LTS & Feature-Adoption Gate for enhanced-loan-management.
 */
class DependencyUpgradeFeatureAdoptionLockedTest {

    private static final String EXPECTED_TEMURIN_JRE25_DIGEST =
            "sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89";
    private static final String EXPECTED_TEMURIN_JDK25_DIGEST =
            "sha256:22edbb1021420ae6e248519d1af07577742314d67d4c60fcbb2e285b7e47fa78";
    private static final String EXPECTED_GRADLE_JDK25_DIGEST =
            "sha256:bf1f517ebda2ef27d44bb3aeb3d052524a2a11a5ffc3cba532c8b088f889580e";
    private static final String EXPECTED_DISTROLESS_JAVA25_DIGEST =
            "sha256:1824306a43ade0e23658a606e8b6bd4422778a5e5d437cfc7c4035dce32396ca";

    @Test
    void repositoryWorkspaceSatisfiesJava25LtsDependencyTargetsDigestPinnedDockerfilesAndAdoptionGate() {
        Path repoRoot = resolveRepoRoot();
        DependencyUpgradeGateEvaluator evaluator = new DependencyUpgradeGateEvaluator();

        UpgradeGateEvaluationReport report = evaluator.evaluateWorkspace(repoRoot);

        assertThat(report.passed())
                .as("ELMS-105 workspace evaluation must pass with zero violations: %s", report.violations())
                .isTrue();
        assertThat(report.violations()).isEmpty();
        assertThat(report.javaTargetVersion()).isEqualTo(25);
        assertThat(report.springBootVersion()).isEqualTo("3.5.16");
        assertThat(report.gradleWrapperVersion()).isEqualTo("9.9.4");
        assertThat(report.testcontainersVersion()).isEqualTo("1.21.4");
        assertThat(report.openFeignVersion()).isEqualTo("4.3.3");
        assertThat(report.evaluatedDockerfileCount()).isGreaterThanOrEqualTo(18);
        assertThat(report.releaseNotesDiffVerified()).isTrue();
        assertThat(report.adoptionDispositionVerified()).isTrue();
        assertThat(report.dependabotVisibilityLimitationRecorded()).isTrue();
        assertThat(report.reportSha256()).hasSize(64);
    }

    @Test
    void allDockerfilesEliminateDeprecatedOpenJdkAndPinJava25ImagesBySha256Digest() throws IOException {
        Path repoRoot = resolveRepoRoot();
        DependencyUpgradeGateEvaluator evaluator = new DependencyUpgradeGateEvaluator();

        List<DockerfileInspectionResult> results = evaluator.inspectDockerfiles(repoRoot);

        assertThat(results).hasSizeGreaterThanOrEqualTo(18);
        for (DockerfileInspectionResult result : results) {
            assertThat(result.compliant())
                    .as("Dockerfile %s must be Java 25 LTS & SHA-256 digest compliant: %s",
                            result.relativePath(), result.violations())
                    .isTrue();
            assertThat(result.externalBaseImages()).isNotEmpty();
            for (String baseImage : result.externalBaseImages()) {
                assertThat(baseImage).doesNotContain("openjdk:");
                assertThat(baseImage).contains("@sha256:");
                assertThat(baseImage).containsAnyOf(
                        EXPECTED_TEMURIN_JRE25_DIGEST,
                        EXPECTED_TEMURIN_JDK25_DIGEST,
                        EXPECTED_GRADLE_JDK25_DIGEST,
                        EXPECTED_DISTROLESS_JAVA25_DIGEST
                );
            }
        }
    }

    @Test
    void invalidJava21OrJava26ToolchainFailsClosedWithoutPartialState(@TempDir Path tempDir) throws IOException {
        seedValidSyntheticWorkspace(tempDir);
        Files.writeString(
                tempDir.resolve("build.gradle"),
                """
                plugins {
                    id 'java'
                    id 'org.springframework.boot' version '3.5.16'
                    id 'io.spring.dependency-management' version '1.1.7'
                }
                java {
                    toolchain {
                        languageVersion = JavaLanguageVersion.of(26)
                    }
                    sourceCompatibility = JavaVersion.VERSION_21
                    targetCompatibility = JavaVersion.VERSION_21
                }
                dependencies {
                    implementation 'org.springframework.cloud:spring-cloud-starter-openfeign:4.3.3'
                }
                """,
                StandardCharsets.UTF_8
        );
        List<Path> snapshotBefore = listFilesSorted(tempDir);

        DependencyUpgradeGateEvaluator evaluator = new DependencyUpgradeGateEvaluator();
        UpgradeGateEvaluationReport report = evaluator.evaluateWorkspace(tempDir);

        assertThat(report.passed()).isFalse();
        assertThat(report.violations())
                .extracting(UpgradeGateViolation::code)
                .contains("JAVA_26_FORBIDDEN", "JAVA_21_LEGACY_TARGET");
        assertThatThrownBy(() -> evaluator.enforceWorkspaceOrThrow(tempDir))
                .isInstanceOf(DependencyUpgradeGateException.class)
                .hasMessageContaining("JAVA_26_FORBIDDEN");
        assertThat(listFilesSorted(tempDir)).isEqualTo(snapshotBefore);
    }

    @Test
    void deprecatedOpenJdkOrUnpinnedDockerBaseImageFailsClosed(@TempDir Path tempDir) throws IOException {
        seedValidSyntheticWorkspace(tempDir);
        Files.writeString(
                tempDir.resolve("Dockerfile"),
                """
                FROM openjdk:21-jdk-alpine AS builder
                FROM eclipse-temurin:25-jre-alpine AS runtime
                """,
                StandardCharsets.UTF_8
        );

        DependencyUpgradeGateEvaluator evaluator = new DependencyUpgradeGateEvaluator();
        UpgradeGateEvaluationReport report = evaluator.evaluateWorkspace(tempDir);

        assertThat(report.passed()).isFalse();
        assertThat(report.violations())
                .extracting(UpgradeGateViolation::code)
                .contains("DEPRECATED_OPENJDK_IMAGE", "UNPINNED_DOCKER_IMAGE");
    }

    @Test
    void missingReleaseNotesDiffSectionOrMissingAdoptionDispositionFailsClosed(@TempDir Path tempDir)
            throws IOException {
        seedValidSyntheticWorkspace(tempDir);
        Files.writeString(
                tempDir.resolve("docs/audit/ELMS-105-DEPENDENCY-UPGRADE-FEATURE-ADOPTION-REPORT.md"),
                """
                # Incomplete Report
                Only mentions Java 25 LTS without breaking changes, deprecations, removed APIs, or disposition table.
                """,
                StandardCharsets.UTF_8
        );

        DependencyUpgradeGateEvaluator evaluator = new DependencyUpgradeGateEvaluator();
        UpgradeGateEvaluationReport report = evaluator.evaluateWorkspace(tempDir);

        assertThat(report.passed()).isFalse();
        assertThat(report.releaseNotesDiffVerified()).isFalse();
        assertThat(report.adoptionDispositionVerified()).isFalse();
        assertThat(report.violations())
                .extracting(UpgradeGateViolation::code)
                .contains("MISSING_RELEASE_NOTES_DIFF_SECTION", "MISSING_ADOPTION_DISPOSITION");
    }

    @Test
    void consecutiveEvaluationsAreDeterministicIdempotentAndSideEffectFree() throws IOException {
        Path repoRoot = resolveRepoRoot();
        DependencyUpgradeGateEvaluator evaluator = new DependencyUpgradeGateEvaluator();

        UpgradeGateEvaluationReport first = evaluator.evaluateWorkspace(repoRoot);
        UpgradeGateEvaluationReport second = evaluator.evaluateWorkspace(repoRoot);

        assertThat(first.passed()).isTrue();
        assertThat(second).isEqualTo(first);
        assertThat(second.reportSha256()).isEqualTo(first.reportSha256());
    }

    private static void seedValidSyntheticWorkspace(Path root) throws IOException {
        Files.createDirectories(root.resolve("gradle/wrapper"));
        Files.createDirectories(root.resolve("gradle/builds"));
        Files.createDirectories(root.resolve("lend-acceptance-tests"));
        Files.createDirectories(root.resolve("lending-runtime"));
        Files.createDirectories(root.resolve(".github/workflows"));
        Files.createDirectories(root.resolve("docs/audit"));

        Files.writeString(
                root.resolve("gradle/wrapper/gradle-wrapper.properties"),
                "distributionUrl=https\\://services.gradle.org/distributions/gradle-9.9.4-bin.zip\n",
                StandardCharsets.UTF_8
        );
        String rootBuild = """
                plugins {
                    id 'java'
                    id 'org.springframework.boot' version '3.5.16'
                    id 'io.spring.dependency-management' version '1.1.7'
                }
                java {
                    toolchain {
                        languageVersion = JavaLanguageVersion.of(25)
                    }
                    sourceCompatibility = JavaVersion.VERSION_25
                    targetCompatibility = JavaVersion.VERSION_25
                }
                dependencies {
                    implementation 'org.springframework.cloud:spring-cloud-starter-openfeign:4.3.3'
                }
                """;
        Files.writeString(root.resolve("build.gradle"), rootBuild, StandardCharsets.UTF_8);
        Files.writeString(root.resolve("build-simple.gradle"), rootBuild, StandardCharsets.UTF_8);
        Files.writeString(root.resolve("gradle/builds/build-simple.gradle"), rootBuild, StandardCharsets.UTF_8);
        Files.writeString(root.resolve("gradle/builds/temp-build.gradle"), rootBuild, StandardCharsets.UTF_8);
        Files.writeString(root.resolve("gradle/builds/build-native.gradle"), rootBuild, StandardCharsets.UTF_8);
        Files.writeString(
                root.resolve("gradle/java21-features.gradle"),
                "sourceCompatibility = JavaVersion.VERSION_25\ntargetCompatibility = JavaVersion.VERSION_25\n",
                StandardCharsets.UTF_8
        );
        String subBuild = """
                dependencies {
                    testImplementation 'org.testcontainers:junit-jupiter:1.21.4'
                    testImplementation 'org.testcontainers:postgresql:1.21.4'
                    testImplementation 'org.testcontainers:kafka:1.21.4'
                }
                """;
        Files.writeString(root.resolve("lend-acceptance-tests/build.gradle"), subBuild, StandardCharsets.UTF_8);
        Files.writeString(root.resolve("lending-runtime/build.gradle"), subBuild, StandardCharsets.UTF_8);
        Files.writeString(
                root.resolve(".github/workflows/required-gates.yml"),
                "java-version: '25'\n",
                StandardCharsets.UTF_8
        );
        Files.writeString(
                root.resolve("Dockerfile"),
                "FROM gradle:9.9.4-jdk25-alpine@" + EXPECTED_GRADLE_JDK25_DIGEST + " AS builder\n"
                        + "FROM eclipse-temurin:25-jre-alpine@" + EXPECTED_TEMURIN_JRE25_DIGEST + " AS runtime\n",
                StandardCharsets.UTF_8
        );
        Files.writeString(
                root.resolve("docs/audit/ELMS-105-DEPENDENCY-UPGRADE-FEATURE-ADOPTION-REPORT.md"),
                """
                # ELMS-105 Release-Notes Diff & Feature-Adoption Gate Report
                ## Release-Notes Diff Report
                - Java 21 -> 25 LTS
                - Spring Boot 3.4.3 -> 3.5.16 (staged major 4.2.1 deferred)
                - Gradle 8.14.2 -> 9.9.4
                - Testcontainers 1.20.5 -> 1.21.4 (staged 2.0.5 coordinate migration deferred)
                - spring-cloud-starter-openfeign 4.1.4 -> 4.3.3
                - Docker Base & Builder Images
                ### Breaking Changes and Changed Defaults
                checked: used / not used (`build.gradle`, `lending-runtime/build.gradle`)
                ### Deprecations
                checked: used / not used (`gradle/java21-features.gradle`)
                ### Removed APIs
                checked: used / not used (`src/main/java`)
                ### New Features
                checked: used / not used (`lend-acceptance-tests/build.gradle`)
                ## Adoption Follow-Ups and Justified No-Adoption Record
                - Justified No-Adoption Record and Proposed Follow-Up Cards (`UC-ELMS-03` -> `ELMS-FS-DEP-01` -> `ELMS-F-DEP-02`)
                ## Informational Limitations
                - Dependabot alerts HTTP 403 ("Resource not accessible by integration") recorded without modifying GitHub settings.
                """,
                StandardCharsets.UTF_8
        );
    }

    private static List<Path> listFilesSorted(Path root) throws IOException {
        try (var stream = Files.walk(root)) {
            return stream.filter(Files::isRegularFile).map(root::relativize).sorted().toList();
        }
    }

    private static Path resolveRepoRoot() {
        Path cwd = Path.of("").toAbsolutePath().normalize();
        for (Path p = cwd; p != null; p = p.getParent()) {
            if (Files.isRegularFile(p.resolve("settings.gradle"))
                    && Files.isDirectory(p.resolve("lending-runtime"))) {
                return p;
            }
        }
        return cwd;
    }
}
