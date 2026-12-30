package com.loanmanagement.governance;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Locked governance test for ELMS-119 (Dispatch 12: Java 25 LTS, Spring Boot 4.2.1, Gradle 9.9.4, digest Dockerfiles).
 * Committed read-only (chmod 444) before any upgrade; never edited afterwards.
 */
class Elms119DepUpgradesLockedTest {

    private static final List<String> DOCKERFILES = List.of(
            "Dockerfile",
            "Dockerfile.customer-service",
            "Dockerfile.loan-service",
            "Dockerfile.party-service",
            "Dockerfile.payment-service"
    );

    private static Path repoRoot() {
        return Path.of("").toAbsolutePath();
    }

    @Test
    void buildAndWrapperTargetJava25SpringBoot421AndGradle994() throws Exception {
        Path root = repoRoot();
        String buildGradle = Files.readString(root.resolve("build.gradle"));
        assertThat(buildGradle)
                .contains("id 'org.springframework.boot' version '4.2.1'")
                .contains("JavaVersion.VERSION_25")
                .doesNotContain("JavaVersion.VERSION_21")
                .doesNotContain("1.0.0-M5");

        String wrapper = Files.readString(root.resolve("gradle/wrapper/gradle-wrapper.properties"));
        assertThat(wrapper).contains("gradle-9.9.4");
    }

    @Test
    void allFiveDockerfilesUseDigestPinnedJava25LtsRuntime() throws Exception {
        Path root = repoRoot();
        for (String df : DOCKERFILES) {
            String content = Files.readString(root.resolve(df));
            assertThat(content)
                    .as("%s must use digest-pinned Java 25 LTS JRE runtime", df)
                    .contains("eclipse-temurin:25.0.5.1_2-jre-alpine-3.24@sha256:")
                    .doesNotContain("21-jre")
                    .doesNotContain("21-jdk")
                    .doesNotContain("jdk21");
        }
    }

    @Test
    void gherkinAndAdoptionGateExist() {
        Path root = repoRoot();
        assertThat(root.resolve("docs/features/lend/adm/18_enhanced_loan_dependency_upgrades.feature")).exists();
        assertThat(root.resolve("docs/audit/ELMS-119-FEATURE-ADOPTION.md")).exists();
    }
}
