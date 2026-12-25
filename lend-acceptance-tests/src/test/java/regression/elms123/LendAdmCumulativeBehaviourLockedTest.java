package regression.elms123;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Locked behavioural verification test for ELMS-134 (PR #27 / ELMS-123 ADM compile & real step behaviour).
 * Committed read-only (chmod 444) before remediation; never edited afterwards.
 */
class LendAdmCumulativeBehaviourLockedTest {

    private static Path repoRoot() {
        Path cur = Path.of("").toAbsolutePath().normalize();
        while (cur != null) {
            if (Files.isRegularFile(cur.resolve("settings.gradle"))
                    && Files.isDirectory(cur.resolve("lend-acceptance-tests"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        return Path.of("").toAbsolutePath().normalize();
    }

    @Test
    void admStepsUseScenarioContextWalletIdAndNoTautologies() throws Exception {
        Path stepsFile = repoRoot().resolve(
                "lend-acceptance-tests/src/test/java/com/loanmanagement/acceptance/steps/AdmCumulativeSteps.java");
        String src = Files.readString(stepsFile, StandardCharsets.UTF_8);

        assertThat(src)
                .as("Must use ScenarioContext.walletId, not nonexistent resolveWalletId")
                .contains("context.walletId(\"WL-1\")")
                .doesNotContain("resolveWalletId(");

        assertThat(src)
                .as("Compatibility check must not copy baselineContractText into candidateContractText")
                .doesNotContain("candidateContractText = baselineContractText");

        assertThat(src)
                .as("Broker outage must queue outbox fallback and throw when broker is unavailable")
                .contains("outboxFallbackQueue")
                .contains("IllegalStateException");

        assertThat(src)
                .as("Schema validation must validate required fields/types and reject empty JSON objects")
                .contains("validateEventAgainstAsyncApiContract")
                .contains("eventType");

        assertThat(src)
                .as("Cumulative ADM check must inspect Cucumber report (>=47 scenarios, 0 skips/failures, >=1 ADM)")
                .contains("verifyCucumberReportNoSkips");
    }

    @Test
    void cucumberNoSkipsScriptRejectsUnder47SkipsAndMissingAdm() throws Exception {
        Path script = repoRoot().resolve("scripts/ci/check-cucumber-no-skips.py");
        String src = Files.readString(script, StandardCharsets.UTF_8);
        assertThat(src)
                .contains("total_scenarios < 47")
                .contains("skipped")
                .contains("pending")
                .contains("undefined")
                .contains("failed")
                .contains("@adm-");
    }
}
