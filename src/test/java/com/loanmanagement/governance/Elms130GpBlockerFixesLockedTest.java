package com.loanmanagement.governance;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Locked governance test for ELMS-130 (Enhanced ELMS-117 GP v4.0 BLOCKER & CRITICAL fixes).
 * Committed read-only (chmod 444) before remediation; never edited afterwards.
 */
class Elms130GpBlockerFixesLockedTest {

    private static Path repoRoot() {
        return Path.of("").toAbsolutePath();
    }

    @Test
    void ddlAutoValidateAndOpenInViewFalseAcrossTargetProfiles() throws Exception {
        Path root = repoRoot();
        for (String rel : List.of(
                "src/main/resources/application-enterprise-minimal.yml",
                "src/main/resources/application-docker.yml",
                "src/main/resources/application-simple.yml")) {
            String yml = Files.readString(root.resolve(rel), StandardCharsets.UTF_8);
            assertThat(yml)
                    .as("%s must use ddl-auto: validate and open-in-view: false", rel)
                    .contains("ddl-auto: validate")
                    .doesNotContain("ddl-auto: update")
                    .doesNotContain("ddl-auto: create-drop")
                    .contains("open-in-view: false");
        }
    }

    @Test
    void enterpriseMinimalRemovesCleartextLocalhostOidcFallback() throws Exception {
        Path root = repoRoot();
        String yml = Files.readString(
                root.resolve("src/main/resources/application-enterprise-minimal.yml"),
                StandardCharsets.UTF_8);
        assertThat(yml)
                .as("application-enterprise-minimal.yml must not contain cleartext http://localhost:8091 OIDC fallback")
                .doesNotContain("http://localhost:8091");
    }

    @Test
    void fiveDockerfilesPinSha256Java25LtsDigest() throws Exception {
        Path root = repoRoot();
        for (String df : List.of(
                "Dockerfile",
                "Dockerfile.customer-service",
                "Dockerfile.loan-service",
                "Dockerfile.party-service",
                "Dockerfile.payment-service")) {
            String content = Files.readString(root.resolve(df), StandardCharsets.UTF_8);
            assertThat(content)
                    .as("%s must pin @sha256: Java 25 LTS JRE digest", df)
                    .contains("eclipse-temurin:25.0.5.1_2-jre-alpine-3.24@sha256:");
        }
    }

    @Test
    void gherkinFeatureExists() {
        assertThat(repoRoot().resolve("docs/features/lend/adm/22_enhanced_loan_gp_blocker_fixes.feature")).exists();
    }
}
