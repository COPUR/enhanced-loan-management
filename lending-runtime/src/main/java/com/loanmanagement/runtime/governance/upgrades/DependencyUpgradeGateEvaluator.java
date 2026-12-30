package com.loanmanagement.runtime.governance.upgrades;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Pure read-only workspace evaluator enforcing ELMS-105 Java 25 LTS migration,
 * dependency version targets, Dockerfile SHA-256 digest pinning, and the
 * release-notes diff / feature-adoption gate.
 */
public final class DependencyUpgradeGateEvaluator {

    public static final int TARGET_JAVA_LTS_VERSION = 25;
    public static final String TARGET_SPRING_BOOT_VERSION = "3.5.16";
    public static final String TARGET_GRADLE_WRAPPER_VERSION = "9.9.4";
    public static final String TARGET_TESTCONTAINERS_VERSION = "1.21.4";
    public static final String TARGET_OPENFEIGN_VERSION = "4.3.3";
    public static final String REPORT_RELATIVE_PATH =
            "docs/audit/ELMS-105-DEPENDENCY-UPGRADE-FEATURE-ADOPTION-REPORT.md";

    private static final Pattern SPRING_BOOT_PLUGIN_PATTERN = Pattern.compile(
            "id\\s+['\"]org\\.springframework\\.boot['\"]\\s+version\\s+['\"]([^'\"]+)['\"]");
    private static final Pattern JAVA_TOOLCHAIN_PATTERN = Pattern.compile(
            "JavaLanguageVersion\\.of\\(\\s*(\\d+)\\s*\\)");
    private static final Pattern JAVA_VERSION_ENUM_PATTERN = Pattern.compile(
            "JavaVersion\\.VERSION_(\\d+)");
    private static final Pattern JAVA_STRING_COMPAT_PATTERN = Pattern.compile(
            "(?:sourceCompatibility|targetCompatibility)\\s*=\\s*['\"](\\d+)['\"]");
    private static final Pattern GRADLE_WRAPPER_URL_PATTERN = Pattern.compile(
            "gradle-([0-9]+\\.[0-9]+(?:\\.[0-9]+)?)-bin\\.zip");
    private static final Pattern OPENFEIGN_VERSION_PATTERN = Pattern.compile(
            "org\\.springframework\\.cloud:spring-cloud-starter-openfeign:([^'\"\\s]+)");
    private static final Pattern TESTCONTAINERS_VERSION_PATTERN = Pattern.compile(
            "org\\.testcontainers:(?:junit-jupiter|postgresql|kafka):([^'\"\\s]+)");
    private static final Pattern WORKFLOW_JAVA_VERSION_PATTERN = Pattern.compile(
            "java-version:\\s*['\"]?(\\d+)['\"]?");
    private static final Pattern DOCKER_FROM_PATTERN = Pattern.compile(
            "(?i)^FROM\\s+(?:--platform=\\S+\\s+)?(\\S+)(?:\\s+AS\\s+([A-Za-z0-9._-]+))?\\s*$");
    private static final Pattern DIGEST_SUFFIX_PATTERN = Pattern.compile(
            "@sha256:[0-9a-f]{64}$");

    private static final List<String> GRADLE_FILES_TO_CHECK = List.of(
            "build.gradle",
            "build-simple.gradle",
            "gradle/java21-features.gradle",
            "gradle/builds/build-simple.gradle",
            "gradle/builds/temp-build.gradle",
            "gradle/builds/build-native.gradle"
    );

    private static final List<String> TESTCONTAINERS_MODULES = List.of(
            "lend-acceptance-tests/build.gradle",
            "lending-runtime/build.gradle"
    );

    public UpgradeGateEvaluationReport evaluateWorkspace(Path workspaceRoot) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        if (!Files.isDirectory(workspaceRoot)) {
            throw new IllegalArgumentException("workspaceRoot does not exist or is not a directory: " + workspaceRoot);
        }

        List<UpgradeGateViolation> violations = new ArrayList<>();
        int detectedJavaVersion = evaluateGradleJavaAndBootTargets(workspaceRoot, violations);
        String springBootVersion = extractFirstMatch(
                workspaceRoot.resolve("build.gradle"), SPRING_BOOT_PLUGIN_PATTERN, "UNKNOWN");
        String openFeignVersion = evaluateOpenFeignTarget(workspaceRoot, violations);
        String gradleVersion = evaluateGradleWrapperTarget(workspaceRoot, violations);
        String testcontainersVersion = evaluateTestcontainersTargets(workspaceRoot, violations);
        evaluateCiWorkflowJavaVersion(workspaceRoot, violations);

        List<DockerfileInspectionResult> dockerfileResults = inspectDockerfiles(workspaceRoot);
        if (dockerfileResults.isEmpty()) {
            violations.add(new UpgradeGateViolation(
                    "NO_DOCKERFILES_FOUND", "Dockerfile", "No Dockerfiles found in workspace"));
        }
        for (DockerfileInspectionResult df : dockerfileResults) {
            violations.addAll(df.violations());
        }

        ReportCheckOutcome reportOutcome = evaluateAdoptionReport(workspaceRoot, violations);

        boolean passed = violations.isEmpty();
        String canonicalPayload = buildCanonicalHashPayload(
                passed,
                detectedJavaVersion,
                springBootVersion,
                gradleVersion,
                testcontainersVersion,
                openFeignVersion,
                dockerfileResults.size(),
                reportOutcome,
                violations
        );

        return new UpgradeGateEvaluationReport(
                passed,
                detectedJavaVersion,
                springBootVersion,
                gradleVersion,
                testcontainersVersion,
                openFeignVersion,
                dockerfileResults.size(),
                reportOutcome.diffVerified(),
                reportOutcome.dispositionVerified(),
                reportOutcome.dependabotLimitationRecorded(),
                violations,
                sha256Hex(canonicalPayload)
        );
    }

    public UpgradeGateEvaluationReport enforceWorkspaceOrThrow(Path workspaceRoot) {
        UpgradeGateEvaluationReport report = evaluateWorkspace(workspaceRoot);
        if (!report.passed()) {
            throw new DependencyUpgradeGateException(report.violations());
        }
        return report;
    }

    public List<DockerfileInspectionResult> inspectDockerfiles(Path workspaceRoot) {
        Objects.requireNonNull(workspaceRoot, "workspaceRoot must not be null");
        List<Path> dockerfiles = discoverDockerfiles(workspaceRoot);
        List<DockerfileInspectionResult> results = new ArrayList<>(dockerfiles.size());
        for (Path dockerfile : dockerfiles) {
            String rel = workspaceRoot.relativize(dockerfile).toString().replace('\\', '/');
            results.add(inspectSingleDockerfile(dockerfile, rel));
        }
        return results;
    }

    private static int evaluateGradleJavaAndBootTargets(
            Path root, List<UpgradeGateViolation> violations) {
        int observedJavaVersion = 0;
        Path rootBuild = root.resolve("build.gradle");
        if (!Files.isRegularFile(rootBuild)) {
            violations.add(new UpgradeGateViolation(
                    "MISSING_BUILD_GRADLE", "build.gradle", "Root build.gradle is missing"));
            return observedJavaVersion;
        }

        for (String relPath : GRADLE_FILES_TO_CHECK) {
            Path file = root.resolve(relPath);
            if (!Files.isRegularFile(file)) {
                continue;
            }
            String content = readUtf8(file);
            observedJavaVersion = inspectJavaDeclarations(relPath, content, observedJavaVersion, violations);

            Matcher bootMatcher = SPRING_BOOT_PLUGIN_PATTERN.matcher(content);
            while (bootMatcher.find()) {
                String bootVer = bootMatcher.group(1);
                if (!TARGET_SPRING_BOOT_VERSION.equals(bootVer)) {
                    violations.add(new UpgradeGateViolation(
                            "OUTDATED_SPRING_BOOT_VERSION",
                            relPath,
                            "Expected Spring Boot " + TARGET_SPRING_BOOT_VERSION + " but found " + bootVer));
                }
            }
        }
        return observedJavaVersion;
    }

    private static int inspectJavaDeclarations(
            String relPath, String content, int currentObserved, List<UpgradeGateViolation> violations) {
        int observed = currentObserved;
        List<Integer> foundVersions = new ArrayList<>();
        collectIntegers(JAVA_TOOLCHAIN_PATTERN.matcher(content), foundVersions);
        collectIntegers(JAVA_VERSION_ENUM_PATTERN.matcher(content), foundVersions);
        collectIntegers(JAVA_STRING_COMPAT_PATTERN.matcher(content), foundVersions);

        if (foundVersions.isEmpty()) {
            violations.add(new UpgradeGateViolation(
                    "MISSING_JAVA_TARGET", relPath, "No Java toolchain or compatibility declaration found"));
            return observed;
        }

        for (int ver : foundVersions) {
            observed = ver;
            if (ver == 26) {
                violations.add(new UpgradeGateViolation(
                        "JAVA_26_FORBIDDEN", relPath, "Java 26 is strictly forbidden by project LTS policy"));
            } else if (ver == 21) {
                violations.add(new UpgradeGateViolation(
                        "JAVA_21_LEGACY_TARGET", relPath, "Legacy Java 21 declaration remains in " + relPath));
            } else if (ver != TARGET_JAVA_LTS_VERSION) {
                violations.add(new UpgradeGateViolation(
                        "UNSUPPORTED_JAVA_TARGET",
                        relPath,
                        "Expected Java 25 LTS but found Java " + ver));
            }
        }
        return observed;
    }

    private static void collectIntegers(Matcher matcher, List<Integer> destination) {
        while (matcher.find()) {
            destination.add(Integer.parseInt(matcher.group(1)));
        }
    }

    private static String evaluateOpenFeignTarget(Path root, List<UpgradeGateViolation> violations) {
        Path rootBuild = root.resolve("build.gradle");
        if (!Files.isRegularFile(rootBuild)) {
            return "UNKNOWN";
        }
        String content = readUtf8(rootBuild);
        Matcher matcher = OPENFEIGN_VERSION_PATTERN.matcher(content);
        String detected = "UNKNOWN";
        boolean found = false;
        while (matcher.find()) {
            found = true;
            detected = matcher.group(1);
            if (!TARGET_OPENFEIGN_VERSION.equals(detected)) {
                violations.add(new UpgradeGateViolation(
                        "OUTDATED_OPENFEIGN_VERSION",
                        "build.gradle",
                        "Expected spring-cloud-starter-openfeign " + TARGET_OPENFEIGN_VERSION
                                + " but found " + detected));
            }
        }
        if (!found) {
            violations.add(new UpgradeGateViolation(
                    "MISSING_OPENFEIGN_DEPENDENCY",
                    "build.gradle",
                    "Expected explicit spring-cloud-starter-openfeign declaration"));
        }
        return detected;
    }

    private static String evaluateGradleWrapperTarget(Path root, List<UpgradeGateViolation> violations) {
        String relPath = "gradle/wrapper/gradle-wrapper.properties";
        Path wrapperProps = root.resolve(relPath);
        if (!Files.isRegularFile(wrapperProps)) {
            violations.add(new UpgradeGateViolation(
                    "MISSING_GRADLE_WRAPPER", relPath, "gradle-wrapper.properties is missing"));
            return "UNKNOWN";
        }
        String detected = extractFirstMatch(wrapperProps, GRADLE_WRAPPER_URL_PATTERN, "UNKNOWN");
        if (!TARGET_GRADLE_WRAPPER_VERSION.equals(detected)) {
            violations.add(new UpgradeGateViolation(
                    "OUTDATED_GRADLE_WRAPPER",
                    relPath,
                    "Expected Gradle wrapper " + TARGET_GRADLE_WRAPPER_VERSION + " but found " + detected));
        }
        return detected;
    }

    private static String evaluateTestcontainersTargets(Path root, List<UpgradeGateViolation> violations) {
        String detected = "UNKNOWN";
        for (String relPath : TESTCONTAINERS_MODULES) {
            Path file = root.resolve(relPath);
            if (!Files.isRegularFile(file)) {
                violations.add(new UpgradeGateViolation(
                        "MISSING_MODULE_BUILD_FILE", relPath, "Expected module build file " + relPath));
                continue;
            }
            Matcher matcher = TESTCONTAINERS_VERSION_PATTERN.matcher(readUtf8(file));
            boolean foundInModule = false;
            while (matcher.find()) {
                foundInModule = true;
                detected = matcher.group(1);
                if (!TARGET_TESTCONTAINERS_VERSION.equals(detected)) {
                    violations.add(new UpgradeGateViolation(
                            "OUTDATED_TESTCONTAINERS_VERSION",
                            relPath,
                            "Expected Testcontainers " + TARGET_TESTCONTAINERS_VERSION + " but found " + detected));
                }
            }
            if (!foundInModule) {
                violations.add(new UpgradeGateViolation(
                        "MISSING_TESTCONTAINERS_PIN", relPath, "No Testcontainers dependency found in " + relPath));
            }
        }
        return detected;
    }

    private static void evaluateCiWorkflowJavaVersion(Path root, List<UpgradeGateViolation> violations) {
        String relPath = ".github/workflows/required-gates.yml";
        Path workflow = root.resolve(relPath);
        if (!Files.isRegularFile(workflow)) {
            violations.add(new UpgradeGateViolation(
                    "MISSING_REQUIRED_GATES_WORKFLOW", relPath, "required-gates.yml is missing"));
            return;
        }
        Matcher matcher = WORKFLOW_JAVA_VERSION_PATTERN.matcher(readUtf8(workflow));
        boolean found = false;
        while (matcher.find()) {
            found = true;
            int javaVer = Integer.parseInt(matcher.group(1));
            if (javaVer == 26) {
                violations.add(new UpgradeGateViolation(
                        "JAVA_26_FORBIDDEN", relPath, "CI workflow must never target Java 26"));
            } else if (javaVer != TARGET_JAVA_LTS_VERSION) {
                violations.add(new UpgradeGateViolation(
                        "CI_WORKFLOW_LEGACY_JAVA",
                        relPath,
                        "Expected CI java-version '25' but found '" + javaVer + "'"));
            }
        }
        if (!found) {
            violations.add(new UpgradeGateViolation(
                    "MISSING_CI_JAVA_VERSION", relPath, "No java-version step found in required-gates.yml"));
        }
    }

    private static DockerfileInspectionResult inspectSingleDockerfile(Path dockerfile, String relPath) {
        List<String> lines = readLinesUtf8(dockerfile);
        Set<String> declaredStageAliases = new HashSet<>();
        List<String> externalBases = new ArrayList<>();
        List<UpgradeGateViolation> violations = new ArrayList<>();

        for (String rawLine : lines) {
            String trimmed = rawLine.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            Matcher matcher = DOCKER_FROM_PATTERN.matcher(trimmed);
            if (!matcher.matches()) {
                continue;
            }
            String imageRef = matcher.group(1);
            String alias = matcher.group(2);
            String normalizedImage = imageRef.toLowerCase(Locale.ROOT);

            if (!declaredStageAliases.contains(normalizedImage) && !"scratch".equals(normalizedImage)) {
                externalBases.add(imageRef);
                validateExternalDockerBaseImage(relPath, imageRef, violations);
            }
            if (alias != null && !alias.isBlank()) {
                declaredStageAliases.add(alias.toLowerCase(Locale.ROOT));
            }
        }

        if (externalBases.isEmpty()) {
            violations.add(new UpgradeGateViolation(
                    "EMPTY_DOCKERFILE_STAGES", relPath, "No external FROM base image found"));
        }
        return new DockerfileInspectionResult(relPath, violations.isEmpty(), externalBases, violations);
    }

    private static void validateExternalDockerBaseImage(
            String relPath, String imageRef, List<UpgradeGateViolation> violations) {
        String lower = imageRef.toLowerCase(Locale.ROOT);
        if (lower.startsWith("openjdk:") || lower.contains("/openjdk:")) {
            violations.add(new UpgradeGateViolation(
                    "DEPRECATED_OPENJDK_IMAGE",
                    relPath,
                    "Deprecated Docker Hub openjdk image is forbidden: " + imageRef));
        }
        if (lower.contains(":21-")
                || lower.contains("jdk21")
                || lower.contains("jre21")
                || lower.contains("java21")) {
            violations.add(new UpgradeGateViolation(
                    "DOCKER_LEGACY_JAVA_21_IMAGE",
                    relPath,
                    "Legacy Java 21 container base image remains: " + imageRef));
        }
        if (lower.contains(":26-")
                || lower.contains("jdk26")
                || lower.contains("jre26")
                || lower.contains("java26")) {
            violations.add(new UpgradeGateViolation(
                    "JAVA_26_FORBIDDEN",
                    relPath,
                    "Non-LTS Java 26 container base image is forbidden: " + imageRef));
        }
        if (!DIGEST_SUFFIX_PATTERN.matcher(lower).find()) {
            violations.add(new UpgradeGateViolation(
                    "UNPINNED_DOCKER_IMAGE",
                    relPath,
                    "Container base image must be pinned by @sha256 digest: " + imageRef));
        }
    }

    private static ReportCheckOutcome evaluateAdoptionReport(
            Path root, List<UpgradeGateViolation> violations) {
        Path reportFile = root.resolve(REPORT_RELATIVE_PATH);
        if (!Files.isRegularFile(reportFile)) {
            violations.add(new UpgradeGateViolation(
                    "MISSING_FEATURE_ADOPTION_REPORT",
                    REPORT_RELATIVE_PATH,
                    "Release-notes diff & feature-adoption gate report is missing"));
            return new ReportCheckOutcome(false, false, false);
        }

        String content = readUtf8(reportFile);
        String lower = content.toLowerCase(Locale.ROOT);

        boolean hasAllDiffCategories = lower.contains("breaking changes")
                && lower.contains("deprecations")
                && lower.contains("removed apis")
                && lower.contains("new features");
        boolean hasAllUpgradeSubjects = lower.contains("java 21")
                && lower.contains("25")
                && lower.contains("spring boot")
                && lower.contains("3.5.16")
                && lower.contains("gradle")
                && lower.contains("9.9.4")
                && lower.contains("testcontainers")
                && lower.contains("1.21.4")
                && lower.contains("openfeign")
                && lower.contains("4.3.3")
                && lower.contains("docker");
        boolean hasUsageEvidence = (lower.contains("not used") || lower.contains("used"))
                && content.contains("build.gradle");

        boolean diffVerified = hasAllDiffCategories && hasAllUpgradeSubjects && hasUsageEvidence;
        if (!diffVerified) {
            violations.add(new UpgradeGateViolation(
                    "MISSING_RELEASE_NOTES_DIFF_SECTION",
                    REPORT_RELATIVE_PATH,
                    "Report must cover breaking changes, deprecations, removed APIs, new features, "
                            + "all upgraded targets, and file-path usage evidence"));
        }

        boolean dispositionVerified = (lower.contains("no-adoption record")
                || lower.contains("adoption follow-up"))
                && content.contains("UC-ELMS-03")
                && content.contains("ELMS-FS-DEP-01");
        if (!dispositionVerified) {
            violations.add(new UpgradeGateViolation(
                    "MISSING_ADOPTION_DISPOSITION",
                    REPORT_RELATIVE_PATH,
                    "Report must include use-case-mapped adoption follow-ups or a justified no-adoption record"));
        }

        boolean dependabotRecorded = lower.contains("dependabot") && content.contains("403");
        if (!dependabotRecorded) {
            violations.add(new UpgradeGateViolation(
                    "MISSING_DEPENDABOT_LIMITATION_NOTE",
                    REPORT_RELATIVE_PATH,
                    "Report must record the informational HTTP 403 Dependabot alert visibility limitation"));
        }

        return new ReportCheckOutcome(diffVerified, dispositionVerified, dependabotRecorded);
    }

    private static List<Path> discoverDockerfiles(Path root) {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> !isExcludedDirectory(root.relativize(p)))
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return "Dockerfile".equals(name) || name.startsWith("Dockerfile.");
                    })
                    .sorted(Comparator.comparing(p -> root.relativize(p).toString().replace('\\', '/')))
                    .toList();
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed scanning Dockerfiles under " + root, ex);
        }
    }

    private static boolean isExcludedDirectory(Path relPath) {
        for (Path part : relPath) {
            String segment = part.toString();
            if (".git".equals(segment)
                    || ".gradle".equals(segment)
                    || "build".equals(segment)
                    || "node_modules".equals(segment)
                    || "target".equals(segment)) {
                return true;
            }
        }
        return false;
    }

    private static String extractFirstMatch(Path file, Pattern pattern, String fallback) {
        if (!Files.isRegularFile(file)) {
            return fallback;
        }
        Matcher matcher = pattern.matcher(readUtf8(file));
        return matcher.find() ? matcher.group(1) : fallback;
    }

    private static String readUtf8(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed reading " + file, ex);
        }
    }

    private static List<String> readLinesUtf8(Path file) {
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed reading lines from " + file, ex);
        }
    }

    private static String buildCanonicalHashPayload(
            boolean passed,
            int javaVersion,
            String bootVersion,
            String gradleVersion,
            String tcVersion,
            String openFeignVersion,
            int dockerfileCount,
            ReportCheckOutcome reportOutcome,
            List<UpgradeGateViolation> violations) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("passed=").append(passed)
                .append("|java=").append(javaVersion)
                .append("|boot=").append(bootVersion)
                .append("|gradle=").append(gradleVersion)
                .append("|tc=").append(tcVersion)
                .append("|feign=").append(openFeignVersion)
                .append("|dockerfiles=").append(dockerfileCount)
                .append("|diff=").append(reportOutcome.diffVerified())
                .append("|disp=").append(reportOutcome.dispositionVerified())
                .append("|dep403=").append(reportOutcome.dependabotLimitationRecorded());
        for (UpgradeGateViolation v : violations) {
            sb.append("|v=").append(v.code()).append('@').append(v.filePath()).append(':').append(v.detail());
        }
        return sb.toString();
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private record ReportCheckOutcome(
            boolean diffVerified,
            boolean dispositionVerified,
            boolean dependabotLimitationRecorded
    ) {
    }
}
