package com.loanmanagement.acceptance.steps;

import com.loanmanagement.runtime.governance.upgrades.DependencyUpgradeGateEvaluator;
import com.loanmanagement.runtime.governance.upgrades.DependencyUpgradeGateException;
import com.loanmanagement.runtime.governance.upgrades.UpgradeGateEvaluationReport;
import com.loanmanagement.runtime.governance.upgrades.UpgradeGateViolation;
import io.cucumber.java.en.Given;
import io.cucumber.java.en.Then;
import io.cucumber.java.en.When;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Executable Cucumber step definitions for ELMS-105:
 * Dependency upgrades, Java 25 LTS migration and feature-adoption gate.
 */
public class Elms105DependencyUpgradeSteps {

    private final DependencyUpgradeGateEvaluator evaluator = new DependencyUpgradeGateEvaluator();
    private Path targetWorkspace;
    private Path syntheticInvalidDir;
    private List<String> invalidDirSnapshotBefore;
    private UpgradeGateEvaluationReport singleReport;
    private UpgradeGateEvaluationReport firstConsecutiveReport;
    private UpgradeGateEvaluationReport secondConsecutiveReport;
    private DependencyUpgradeGateException capturedGateException;

    @Given("the repository workspace is evaluated for {string} dependency modernization")
    public void theRepositoryWorkspaceIsEvaluatedForDependencyModernization(String cardId) {
        assertThat(cardId).isEqualTo("ELMS-105");
        targetWorkspace = resolveRepoRoot();
        singleReport = null;
        firstConsecutiveReport = null;
        secondConsecutiveReport = null;
        capturedGateException = null;
    }

    @When("the dependency upgrade and feature-adoption gate verification runs")
    public void theDependencyUpgradeAndFeatureAdoptionGateVerificationRuns() {
        singleReport = evaluator.enforceWorkspaceOrThrow(targetWorkspace);
    }

    @Then("Java 25 LTS toolchains, aligned dependency targets and digest-pinned Dockerfiles pass")
    public void java25LtsToolchainsAlignedDependencyTargetsAndDigestPinnedDockerfilesPass() {
        assertThat(singleReport).isNotNull();
        assertThat(singleReport.passed()).isTrue();
        assertThat(singleReport.javaTargetVersion()).isEqualTo(25);
        assertThat(singleReport.springBootVersion()).isEqualTo("3.5.16");
        assertThat(singleReport.gradleWrapperVersion()).isEqualTo("9.9.4");
        assertThat(singleReport.testcontainersVersion()).isEqualTo("1.21.4");
        assertThat(singleReport.openFeignVersion()).isEqualTo("4.3.3");
        assertThat(singleReport.evaluatedDockerfileCount()).isGreaterThanOrEqualTo(18);
    }

    @Then("the release-notes diff report and justified no-adoption record pass with zero open violations")
    public void theReleaseNotesDiffReportAndJustifiedNoAdoptionRecordPassWithZeroOpenViolations() {
        assertThat(singleReport).isNotNull();
        assertThat(singleReport.releaseNotesDiffVerified()).isTrue();
        assertThat(singleReport.adoptionDispositionVerified()).isTrue();
        assertThat(singleReport.dependabotVisibilityLimitationRecorded()).isTrue();
        assertThat(singleReport.violations()).isEmpty();
    }

    @Given("a candidate workspace that violates {string} dependency modernization rules")
    public void aCandidateWorkspaceThatViolatesDependencyModernizationRules(String cardId) throws IOException {
        assertThat(cardId).isEqualTo("ELMS-105");
        syntheticInvalidDir = Files.createTempDirectory("elms-105-invalid-candidate-");
        Files.createDirectories(syntheticInvalidDir.resolve(".github/workflows"));
        Files.writeString(
                syntheticInvalidDir.resolve("build.gradle"),
                """
                plugins {
                    id 'org.springframework.boot' version '3.4.3'
                }
                java {
                    toolchain {
                        languageVersion = JavaLanguageVersion.of(26)
                    }
                    sourceCompatibility = JavaVersion.VERSION_21
                }
                """,
                StandardCharsets.UTF_8
        );
        Files.writeString(
                syntheticInvalidDir.resolve("Dockerfile"),
                "FROM openjdk:21-jdk-alpine AS builder\nFROM eclipse-temurin:25-jre-alpine AS runtime\n",
                StandardCharsets.UTF_8
        );
        Files.writeString(
                syntheticInvalidDir.resolve(".github/workflows/required-gates.yml"),
                "java-version: '21'\n",
                StandardCharsets.UTF_8
        );
        invalidDirSnapshotBefore = snapshotFiles(syntheticInvalidDir);
        singleReport = null;
        capturedGateException = null;
    }

    @When("the dependency upgrade and feature-adoption gate verification runs on the invalid candidate")
    public void theDependencyUpgradeAndFeatureAdoptionGateVerificationRunsOnTheInvalidCandidate() {
        singleReport = evaluator.evaluateWorkspace(syntheticInvalidDir);
        try {
            evaluator.enforceWorkspaceOrThrow(syntheticInvalidDir);
        } catch (DependencyUpgradeGateException ex) {
            capturedGateException = ex;
        }
    }

    @Then("the gate rejects the candidate with explicit violation codes and writes zero partial state")
    public void theGateRejectsTheCandidateWithExplicitViolationCodesAndWritesZeroPartialState() throws IOException {
        try {
            assertThat(singleReport).isNotNull();
            assertThat(singleReport.passed()).isFalse();
            assertThat(singleReport.violations())
                    .extracting(UpgradeGateViolation::code)
                    .contains(
                            "JAVA_26_FORBIDDEN",
                            "JAVA_21_LEGACY_TARGET",
                            "DEPRECATED_OPENJDK_IMAGE",
                            "UNPINNED_DOCKER_IMAGE",
                            "MISSING_FEATURE_ADOPTION_REPORT"
                    );
            assertThat(capturedGateException).isNotNull();
            assertThat(snapshotFiles(syntheticInvalidDir)).isEqualTo(invalidDirSnapshotBefore);
        } finally {
            deleteRecursively(syntheticInvalidDir);
        }
    }

    @When("the dependency upgrade and feature-adoption gate verification runs twice consecutively")
    public void theDependencyUpgradeAndFeatureAdoptionGateVerificationRunsTwiceConsecutively() {
        firstConsecutiveReport = evaluator.enforceWorkspaceOrThrow(targetWorkspace);
        secondConsecutiveReport = evaluator.enforceWorkspaceOrThrow(targetWorkspace);
    }

    @Then("both evaluation reports are identical and no duplicate files or side effects are created")
    public void bothEvaluationReportsAreIdenticalAndNoDuplicateFilesOrSideEffectsAreCreated() {
        assertThat(firstConsecutiveReport).isNotNull();
        assertThat(secondConsecutiveReport).isNotNull();
        assertThat(firstConsecutiveReport.passed()).isTrue();
        assertThat(secondConsecutiveReport).isEqualTo(firstConsecutiveReport);
        assertThat(secondConsecutiveReport.reportSha256()).isEqualTo(firstConsecutiveReport.reportSha256());
    }

    private static List<String> snapshotFiles(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile)
                    .map(p -> dir.relativize(p).toString().replace('\\', '/'))
                    .sorted()
                    .toList();
        }
    }

    private static void deleteRecursively(Path dir) throws IOException {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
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
