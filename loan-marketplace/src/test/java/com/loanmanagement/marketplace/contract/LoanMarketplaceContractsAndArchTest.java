package com.loanmanagement.marketplace.contract;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

class LoanMarketplaceContractsAndArchTest {

    @Test
    void openApiAsyncApiAndManifestAreValidAndComplete() throws IOException {
        String openApi = readRepoFile("api/openapi/loan-marketplace-v1.yaml");
        assertThat(openApi).startsWith("openapi: 3.1.0");
        assertThat(openApi).contains("jsonSchemaDialect: https://json-schema.org/draft/2020-12/schema");
        assertThat(openApi).contains("/api/v1/loan-marketplace/offer-requests:");
        assertThat(openApi).contains("/api/v1/loan-marketplace/offer-requests/{requestId}/offers/{offerId}/accept:");
        assertThat(openApi).contains("X-FAPI-Interaction-ID");
        assertThat(openApi).contains("Idempotency-Key");
        assertThat(openApi).contains("DPoP");
        assertThat(openApi).contains("application/problem+json");

        String asyncApi = readRepoFile("api/asyncapi/loan-marketplace-v1.yaml");
        assertThat(asyncApi).startsWith("asyncapi: 3.0.0");
        assertThat(asyncApi).contains("evt.ln.offer.received.v1");
        assertThat(asyncApi).contains("evt.ln.offer.expired.v1");
        assertThat(asyncApi).contains("evt.ln.loan.disbursed.v1");
        assertThat(asyncApi).contains("evt.wallet.credited.v1");
        assertThat(asyncApi).contains("wallet.credit.failed.v1");
        assertThat(asyncApi).contains("ce_id");
        assertThat(asyncApi).contains("ce_type");
        assertThat(asyncApi).contains("ce_specversion");
        assertThat(asyncApi).contains("traceparent");
        assertThat(asyncApi).contains("mandateid");

        String manifest = readRepoFile("api-manifest.yaml");
        assertThat(manifest).contains("api/openapi/loan-marketplace-v1.yaml");
        assertThat(manifest).contains("api/asyncapi/loan-marketplace-v1.yaml");
    }

    @Test
    void enforcesHexagonalLayerBoundaries() {
        JavaClasses classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.loanmanagement.marketplace");

        noClasses().that().resideInAPackage("..domain..")
                .should().dependOnClassesThat().resideInAnyPackage(
                        "..application..", "..infrastructure..", "org.springframework..")
                .check(classes);

        noClasses().that().resideInAPackage("..application..")
                .should().dependOnClassesThat().resideInAnyPackage("..infrastructure..")
                .check(classes);
    }

    @Test
    void marketplaceProductionSourcesHaveZeroOpenFinanceCouplingAndNoControllerMaps() throws IOException {
        Path mainDir = locateRepoRoot().resolve("loan-marketplace/src/main/java");
        assertThat(Files.exists(mainDir)).isTrue();
        try (Stream<Path> walk = Files.walk(mainDir)) {
            List<Path> files = walk.filter(p -> p.toString().endsWith(".java")).toList();
            assertThat(files).isNotEmpty();
            for (Path file : files) {
                String content = Files.readString(file);
                assertThat(content).doesNotContain("openfinance");
                assertThat(content).doesNotContain("openbanking");
                assertThat(content).doesNotContain("opf.");
                if (file.getFileName().toString().endsWith("Controller.java")) {
                    assertThat(content).doesNotContain("Map<String, Object>");
                }
            }
        }
    }

    private static String readRepoFile(String relative) throws IOException {
        return Files.readString(locateRepoRoot().resolve(relative));
    }

    private static Path locateRepoRoot() throws IOException {
        for (Path candidate : List.of(Path.of("."), Path.of(".."), Path.of("../.."))) {
            if (Files.exists(candidate.resolve("settings.gradle"))) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        throw new IOException("Unable to locate repo root");
    }
}
