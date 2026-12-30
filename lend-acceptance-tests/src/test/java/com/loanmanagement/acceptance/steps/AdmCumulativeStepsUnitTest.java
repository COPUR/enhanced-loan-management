package com.loanmanagement.acceptance.steps;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AdmCumulativeStepsUnitTest {

    @Test
    void validateEventRejectsEmptyJsonObjectAndAcceptsTypedDomainPayload() throws Exception {
        String asyncApi = "asyncapi: 3.0.0\nchannels:\n  walletOpened:\n    address: evt.acc.account.v1\n";
        assertThatThrownBy(() -> AdmCumulativeSteps.validateEventAgainstAsyncApiContract(
                "evt.acc.account.v1", "{}", asyncApi))
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> AdmCumulativeSteps.validateEventAgainstAsyncApiContract(
                "evt.acc.account.v1", "{\"unrelated\":\"value\"}", asyncApi))
                .isInstanceOf(AssertionError.class);

        AdmCumulativeSteps.validateEventAgainstAsyncApiContract(
                "evt.acc.account.v1", "{\"eventType\":\"WalletOpened\",\"walletId\":\"WL-1\"}", asyncApi);
    }

    @Test
    void detectOpenApiBreakingChangesFindsRemovedPathsAndOperations() {
        Map<String, Object> baseline = Map.of(
                "paths", Map.of(
                        "/api/v1/wallets", Map.of("post", Map.of(), "get", Map.of()),
                        "/api/v1/wallets/{walletId}", Map.of("get", Map.of())));
        Map<String, Object> compatible = Map.of(
                "paths", Map.of(
                        "/api/v1/wallets", Map.of("post", Map.of(), "get", Map.of()),
                        "/api/v1/wallets/{walletId}", Map.of("get", Map.of(), "delete", Map.of())));
        Map<String, Object> breaking = Map.of(
                "paths", Map.of(
                        "/api/v1/wallets", Map.of("post", Map.of())));

        assertThat(AdmCumulativeSteps.detectOpenApiBreakingChanges(baseline, compatible)).isEmpty();
        assertThat(AdmCumulativeSteps.detectOpenApiBreakingChanges(baseline, breaking))
                .containsExactlyInAnyOrder(
                        "Removed operation: GET /api/v1/wallets",
                        "Removed path: /api/v1/wallets/{walletId}");
    }

    @Test
    void verifyCucumberReportNoSkipsEnforcesMinimumScenariosAdmPresenceAndZeroSkips(@TempDir Path tmp) throws Exception {
        Path valid = tmp.resolve("valid.json");
        Files.writeString(valid, buildCucumberReportJson(47, true, "passed"), StandardCharsets.UTF_8);
        AdmCumulativeSteps.verifyCucumberReportNoSkips(valid);

        Path tooFew = tmp.resolve("too-few.json");
        Files.writeString(tooFew, buildCucumberReportJson(33, true, "passed"), StandardCharsets.UTF_8);
        assertThatThrownBy(() -> AdmCumulativeSteps.verifyCucumberReportNoSkips(tooFew))
                .isInstanceOf(AssertionError.class);

        Path skipped = tmp.resolve("skipped.json");
        Files.writeString(skipped, buildCucumberReportJson(47, true, "skipped"), StandardCharsets.UTF_8);
        assertThatThrownBy(() -> AdmCumulativeSteps.verifyCucumberReportNoSkips(skipped))
                .isInstanceOf(AssertionError.class);

        Path noAdm = tmp.resolve("no-adm.json");
        Files.writeString(noAdm, buildCucumberReportJson(47, false, "passed"), StandardCharsets.UTF_8);
        assertThatThrownBy(() -> AdmCumulativeSteps.verifyCucumberReportNoSkips(noAdm))
                .isInstanceOf(AssertionError.class);
    }

    private static String buildCucumberReportJson(int count, boolean includeAdm, String stepStatus) {
        StringBuilder sb = new StringBuilder("[{\"name\":\"LEND\",\"elements\":[");
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(',');
            String tags = (includeAdm && i == 0) ? "[{\"name\":\"@adm-g\"}]" : "[{\"name\":\"@mvp\"}]";
            sb.append("{\"type\":\"scenario\",\"name\":\"s").append(i)
                    .append("\",\"tags\":").append(tags)
                    .append(",\"steps\":[{\"name\":\"step\",\"result\":{\"status\":\"").append(stepStatus)
                    .append("\"}}]}");
        }
        sb.append("]}]");
        return sb.toString();
    }
}
