package com.loanmanagement.marketplace.contract;

import com.loanmanagement.marketplace.application.exception.OfferExpiredException;
import com.loanmanagement.marketplace.application.exception.WalletDisbursementCompensationException;
import com.loanmanagement.marketplace.application.service.LoanMarketplaceService;
import com.loanmanagement.marketplace.domain.port.FamilyWalletCreditPort;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

class LoanMarketplaceContractsAndArchTest {

    @Test
    @SuppressWarnings("unchecked")
    void openApiAsyncApiAndManifestAreValidAndComplete() throws IOException {
        Path root = AsyncApiSchemaAssert.locateRepoRoot();
        String openApiRaw = Files.readString(root.resolve("api/openapi/loan-marketplace-v1.yaml"));
        assertThat(openApiRaw).startsWith("openapi: 3.1.0");
        Map<String, Object> openApi = new Yaml().load(openApiRaw);
        assertThat(openApi.get("jsonSchemaDialect")).isEqualTo("https://json-schema.org/draft/2020-12/schema");

        Map<String, Object> paths = (Map<String, Object>) openApi.get("paths");
        assertThat(paths).containsKeys(
                "/api/v1/loan-marketplace/offer-requests",
                "/api/v1/loan-marketplace/offer-requests/{requestId}",
                "/api/v1/loan-marketplace/offer-requests/expire",
                "/api/v1/loan-marketplace/offer-requests/{requestId}/offers/{offerId}/accept");

        Map<String, Object> getOp = (Map<String, Object>) ((Map<String, Object>) paths
                .get("/api/v1/loan-marketplace/offer-requests/{requestId}")).get("get");
        Map<String, Object> getResponses = (Map<String, Object>) getOp.get("responses");
        assertThat(getResponses).containsKeys("200", "400", "401", "403", "404");

        Map<String, Object> expireOp = (Map<String, Object>) ((Map<String, Object>) paths
                .get("/api/v1/loan-marketplace/offer-requests/expire")).get("post");
        Map<String, Object> expire200 = (Map<String, Object>) ((Map<String, Object>) expireOp.get("responses")).get("200");
        assertThat((Map<String, Object>) expire200.get("headers")).containsKeys("X-FAPI-Interaction-ID", "traceparent");

        Map<String, Object> components = (Map<String, Object>) openApi.get("components");
        Map<String, Object> securitySchemes = (Map<String, Object>) components.get("securitySchemes");
        assertThat(securitySchemes).containsKey("DPoP");
        Map<String, Object> schemas = (Map<String, Object>) components.get("schemas");
        Map<String, Object> createReqSchema = (Map<String, Object>) schemas.get("CreateOfferRequest");
        assertThat(createReqSchema.get("additionalProperties")).isEqualTo(false);
        Map<String, Object> acceptReqSchema = (Map<String, Object>) schemas.get("AcceptOfferRequest");
        assertThat(acceptReqSchema.get("additionalProperties")).isEqualTo(false);

        AsyncApiSchemaAssert asyncApiAssert = AsyncApiSchemaAssert.loadFromRepo();
        assertThat(asyncApiAssert.declaredAddresses()).containsExactlyInAnyOrder(
                "evt.ln.offer.received.v1",
                "evt.ln.offer.expired.v1",
                "evt.ln.loan.disbursed.v1",
                "evt.wallet.credited.v1",
                "wallet.credit.failed.v1",
                "evt.ln.loan.disbursement-compensated.v1",
                "evt.ln.loan.fully-paid.v1");

        String manifest = Files.readString(root.resolve("api-manifest.yaml"));
        assertThat(manifest).contains("api/openapi/loan-marketplace-v1.yaml");
        assertThat(manifest).contains("api/asyncapi/loan-marketplace-v1.yaml");
    }

    @Test
    void serviceConfiguresNoRollbackForExpiryAndCompensationExceptions() {
        Transactional transactional = LoanMarketplaceService.class.getAnnotation(Transactional.class);
        assertThat(transactional).isNotNull();
        assertThat(transactional.noRollbackFor()).contains(
                OfferExpiredException.class,
                WalletDisbursementCompensationException.class,
                FamilyWalletCreditPort.WalletCreditException.class);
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
        Path mainDir = AsyncApiSchemaAssert.locateRepoRoot().resolve("loan-marketplace/src/main/java");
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
}
