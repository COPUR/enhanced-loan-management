package com.loanmanagement.runtime;

import com.loanmanagement.runtime.persistence.PostgresOutboxRelay;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * CI-executed verification of ELMS-119 / ELMS-130 / ELMS-138 governance invariants
 * and PostgresOutboxRelay argument guards.
 */
class Elms130GovernanceAndOutboxUnitTest {

    private static Path locateRepoRoot() {
        Path cur = Path.of("").toAbsolutePath().normalize();
        while (cur != null) {
            if (Files.isRegularFile(cur.resolve("settings.gradle"))
                    && Files.isDirectory(cur.resolve("lending-runtime"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        return Path.of("").toAbsolutePath().normalize();
    }

    @Test
    void enforcesElms119AndElms130GoldenPrinciplesAcrossBuildDockerfilesProfilesAndOutbox() throws Exception {
        Path root = locateRepoRoot();

        // Locked test files must exist
        assertThat(root.resolve("src/test/java/com/loanmanagement/governance/Elms119DepUpgradesLockedTest.java"))
                .isRegularFile();
        assertThat(root.resolve("src/test/java/com/loanmanagement/governance/Elms130GpBlockerFixesLockedTest.java"))
                .isRegularFile();
        assertThat(root.resolve("src/test/java/regression/elms130/Elms130VersionOutboxBehaviourLockedTest.java"))
                .isRegularFile();

        // Java 25 LTS, Spring Boot 4.2.1, Gradle 9.9.4
        String buildGradle = Files.readString(root.resolve("build.gradle"), StandardCharsets.UTF_8);
        assertThat(buildGradle)
                .contains("id 'org.springframework.boot' version '4.2.1'")
                .contains("JavaVersion.VERSION_25")
                .doesNotContain("JavaVersion.VERSION_21")
                .doesNotContain("1.0.0-M5");
        assertThat(Files.readString(root.resolve("gradle/wrapper/gradle-wrapper.properties"), StandardCharsets.UTF_8))
                .contains("gradle-9.9.4");

        // Digest-pinned Java 25 LTS across all 6 Dockerfiles
        for (String df : List.of(
                "Dockerfile",
                "Dockerfile.customer-service",
                "Dockerfile.loan-service",
                "Dockerfile.party-service",
                "Dockerfile.payment-service",
                "deploy/lend-deliverable/Dockerfile")) {
            String content = Files.readString(root.resolve(df), StandardCharsets.UTF_8);
            assertThat(content)
                    .as("%s must use digest-pinned Java 25 LTS JRE runtime", df)
                    .contains("eclipse-temurin:25.0.5.1_2-jre-alpine-3.24@sha256:")
                    .doesNotContain("21-jre")
                    .doesNotContain("21-jdk")
                    .doesNotContain("jdk21");
        }

        // RULE-DB-09, RULE-DB-13, GP-11 across target profiles
        for (String rel : List.of(
                "src/main/resources/application-enterprise-minimal.yml",
                "src/main/resources/application-docker.yml",
                "src/main/resources/application-simple.yml")) {
            String yml = Files.readString(root.resolve(rel), StandardCharsets.UTF_8);
            assertThat(yml)
                    .contains("ddl-auto: validate")
                    .doesNotContain("ddl-auto: update")
                    .doesNotContain("ddl-auto: create-drop")
                    .contains("open-in-view: false");
        }
        assertThat(Files.readString(
                root.resolve("src/main/resources/application-enterprise-minimal.yml"), StandardCharsets.UTF_8))
                .doesNotContain("http://localhost:8091");

        // RULE-DB-12, RULE-BIAN-01 & CustomExceptions single top-level public type
        String customEx = Files.readString(
                root.resolve("src/main/java/com/bank/infrastructure/resilience/exception/CustomExceptions.java"),
                StandardCharsets.UTF_8);
        Matcher pubMatcher = Pattern.compile(
                "(?m)^public\\s+(?:final\\s+|abstract\\s+)?(?:class|interface|enum|record)\\s+").matcher(customEx);
        int publicTypes = 0;
        while (pubMatcher.find()) {
            publicTypes++;
        }
        assertThat(publicTypes).isLessThanOrEqualTo(1);

        assertThat(Files.readString(
                root.resolve("src/main/java/com/loanmanagement/customer/domain/model/Customer.java"),
                StandardCharsets.UTF_8)).contains("@Version");
        assertThat(Files.readString(
                root.resolve("src/main/java/com/loanmanagement/payment/domain/model/Payment.java"),
                StandardCharsets.UTF_8)).contains("@Version");
        assertThat(Files.readString(
                root.resolve("src/main/java/com/loanmanagement/outbox/TransactionalOutboxRepository.java"),
                StandardCharsets.UTF_8)).contains("@Query").contains("FOR UPDATE SKIP LOCKED");
        assertThat(Files.readString(
                root.resolve("src/main/java/com/loanmanagement/outbox/TransactionalOutboxRelay.java"),
                StandardCharsets.UTF_8)).contains("claimNextBatch").contains("FOR UPDATE SKIP LOCKED");
    }

    @Test
    void outboxRelayValidatesArgumentsAndNonPositiveBatchSize() {
        PostgresOutboxRelay relay = new PostgresOutboxRelay(mock(JdbcTemplate.class));
        assertThatThrownBy(() -> relay.claimNextBatch("  ", 5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(relay.claimNextBatch("worker-1", 0)).isEmpty();
        assertThatThrownBy(() -> relay.saveWalletBalanceWithOptimisticLock(" ", 0L, 100L))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
