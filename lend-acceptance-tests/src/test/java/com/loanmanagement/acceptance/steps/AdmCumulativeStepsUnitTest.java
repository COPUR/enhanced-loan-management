package com.loanmanagement.acceptance.steps;

import com.loanmanagement.acceptance.infrastructure.LendAcceptanceConfig.ResilientAcceptanceMarketplaceOutbox;
import com.loanmanagement.marketplace.application.port.MarketplaceOutboxMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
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
        assertThatThrownBy(() -> AdmCumulativeSteps.validateEventAgainstAsyncApiContract(
                "evt.unknown.topic.v1", "{\"eventType\":\"WalletOpened\",\"walletId\":\"WL-1\"}", asyncApi))
                .isInstanceOf(AssertionError.class);

        AdmCumulativeSteps.validateEventAgainstAsyncApiContract(
                "evt.acc.account.v1", "{\"eventType\":\"WalletOpened\",\"walletId\":\"WL-1\"}", asyncApi);
    }

    @Test
    void validateEventEnforcesRealAsyncApiSchemasRequiredFieldsTypesAndEnums() throws Exception {
        Path root = locateRepoRoot();
        String walletContract = Files.readString(
                root.resolve("lend-acceptance-tests/src/test/resources/contracts/"
                        + "fintechbankx-lendingpayments-loan-lifecycle-core/api/asyncapi/wallet-ledger-v1.yaml"),
                StandardCharsets.UTF_8);

        String validTopUp = """
                {
                  "walletId": "WL-1",
                  "transactionId": "TX-1",
                  "amountMinorUnits": 50000,
                  "balanceAfterMinorUnits": 50000,
                  "currency": "TRY",
                  "referenceId": "TU-1",
                  "rail": "CARD"
                }
                """;
        AdmCumulativeSteps.validateEventAgainstAsyncApiContract(
                "evt.wallet.topped-up.v1", validTopUp, walletContract);

        // Missing required field balanceAfterMinorUnits -> rejected
        String missingRequired = """
                {
                  "walletId": "WL-1",
                  "transactionId": "TX-1",
                  "amountMinorUnits": 50000,
                  "currency": "TRY",
                  "referenceId": "TU-1"
                }
                """;
        assertThatThrownBy(() -> AdmCumulativeSteps.validateEventAgainstAsyncApiContract(
                "evt.wallet.topped-up.v1", missingRequired, walletContract))
                .isInstanceOf(AssertionError.class);

        // Wrong field type (string instead of integer) -> rejected
        String wrongType = """
                {
                  "walletId": "WL-1",
                  "transactionId": "TX-1",
                  "amountMinorUnits": "50000",
                  "balanceAfterMinorUnits": 50000,
                  "currency": "TRY",
                  "referenceId": "TU-1"
                }
                """;
        assertThatThrownBy(() -> AdmCumulativeSteps.validateEventAgainstAsyncApiContract(
                "evt.wallet.topped-up.v1", wrongType, walletContract))
                .isInstanceOf(AssertionError.class);

        // Invalid enum value -> rejected
        String invalidEnum = """
                {
                  "walletId": "WL-1",
                  "transactionId": "TX-1",
                  "amountMinorUnits": 50000,
                  "balanceAfterMinorUnits": 50000,
                  "currency": "BTC",
                  "referenceId": "TU-1"
                }
                """;
        assertThatThrownBy(() -> AdmCumulativeSteps.validateEventAgainstAsyncApiContract(
                "evt.wallet.topped-up.v1", invalidEnum, walletContract))
                .isInstanceOf(AssertionError.class);
    }

    @Test
    void detectOpenApiBreakingChangesFindsRemovedPathsOperationsAndSchemaChanges() {
        Map<String, Object> baseline = Map.of(
                "paths", Map.of(
                        "/api/v1/wallets", Map.of("post", Map.of(), "get", Map.of()),
                        "/api/v1/wallets/{walletId}", Map.of("get", Map.of())),
                "components", Map.of(
                        "schemas", Map.of(
                                "WalletView", Map.of(
                                        "properties", Map.of(
                                                "walletId", Map.of("type", "string"),
                                                "balanceMinorUnits", Map.of("type", "integer"))))));
        Map<String, Object> compatible = Map.of(
                "paths", Map.of(
                        "/api/v1/wallets", Map.of("post", Map.of(), "get", Map.of()),
                        "/api/v1/wallets/{walletId}", Map.of("get", Map.of(), "delete", Map.of())),
                "components", Map.of(
                        "schemas", Map.of(
                                "WalletView", Map.of(
                                        "properties", Map.of(
                                                "walletId", Map.of("type", "string"),
                                                "balanceMinorUnits", Map.of("type", "integer"),
                                                "nickname", Map.of("type", "string"))))));
        Map<String, Object> breaking = Map.of(
                "paths", Map.of(
                        "/api/v1/wallets", Map.of("post", Map.of())),
                "components", Map.of(
                        "schemas", Map.of(
                                "WalletView", Map.of(
                                        "properties", Map.of(
                                                "walletId", Map.of("type", "integer"))))));

        assertThat(AdmCumulativeSteps.detectOpenApiBreakingChanges(baseline, compatible)).isEmpty();
        assertThat(AdmCumulativeSteps.detectOpenApiBreakingChanges(baseline, breaking))
                .containsExactlyInAnyOrder(
                        "Removed operation: GET /api/v1/wallets",
                        "Removed path: /api/v1/wallets/{walletId}",
                        "Removed property: WalletView.balanceMinorUnits",
                        "Changed property type: WalletView.walletId (string -> integer)");
    }

    @Test
    void resilientOutboxBuffersDuringBrokerOutageAndFlushesOnRecovery() {
        List<MarketplaceOutboxMessage> delivered = new ArrayList<>();
        ResilientAcceptanceMarketplaceOutbox outbox = new ResilientAcceptanceMarketplaceOutbox(delivered::add);

        MarketplaceOutboxMessage msg = new MarketplaceOutboxMessage(
                "ce-1",
                "evt.ln.loan.disbursed.v1",
                "1.0",
                "urn:bank:svc-ln-loan-marketplace",
                Instant.parse("2026-12-30T00:00:00Z"),
                "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01",
                "MND-1",
                "REQ-1",
                "{\"disbursementId\":\"DISB-1\"}");

        outbox.setBrokerUnavailable(true);
        assertThatThrownBy(() -> outbox.verifyBrokerReachable("evt.ln.loan.disbursed.v1"))
                .isInstanceOf(IllegalStateException.class);
        outbox.enqueue(msg);
        assertThat(delivered).isEmpty();
        assertThat(outbox.pendingOutbox()).containsExactly(msg);

        List<MarketplaceOutboxMessage> flushed = outbox.recoverAndFlush();
        assertThat(flushed).containsExactly(msg);
        assertThat(delivered).containsExactly(msg);
        assertThat(outbox.pendingOutbox()).isEmpty();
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

    private static Path locateRepoRoot() {
        Path cur = Path.of("").toAbsolutePath().normalize();
        while (cur != null) {
            if (Files.isRegularFile(cur.resolve("settings.gradle"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        return Path.of("").toAbsolutePath().normalize();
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
