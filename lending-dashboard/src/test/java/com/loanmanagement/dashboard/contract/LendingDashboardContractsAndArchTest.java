package com.loanmanagement.dashboard.contract;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

class LendingDashboardContractsAndArchTest {

    private static final String VALID_TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    @Test
    @SuppressWarnings("unchecked")
    void openApi31SpecAndManifestConformStrictly() throws IOException {
        String openApiRaw = readRepoFile("api/openapi/lending-dashboard-v1.yaml");
        assertThat(openApiRaw).doesNotContain("nullable: true");

        Map<String, Object> openApi = new Yaml().load(openApiRaw);
        assertThat(openApi.get("openapi")).isEqualTo("3.1.0");
        assertThat(openApi.get("jsonSchemaDialect")).isEqualTo("https://json-schema.org/draft/2020-12/schema");

        Map<String, Object> paths = (Map<String, Object>) openApi.get("paths");
        assertThat(paths).containsKeys(
                "/api/v1/lend/metrics",
                "/api/v1/lend/dashboard/summary",
                "/api/v1/wallets",
                "/api/v1/loans",
                "/api/v1/loans/{loanId}",
                "/api/v1/loans/{loanId}/payments",
                "/api/v1/lend/mcp/hitl-approvals",
                "/api/v1/lend/mcp/hitl-approvals/{approvalId}/decide");

        Map<String, Object> components = (Map<String, Object>) openApi.get("components");
        assertThat((Map<String, Object>) components.get("securitySchemes")).containsKey("FAPI2_DPoP");

        Map<String, Object> parameters = (Map<String, Object>) components.get("parameters");
        assertThat(parameters).containsKeys(
                "AuthorizationHeader", "DpopHeader", "FapiInteractionId", "TraceparentRequired", "IdempotencyKey");

        // Verify AuthorizationHeader enforces DPoP scheme exclusively (no silent Bearer downgrade)
        String authPattern = (String) ((Map<String, Object>)
                ((Map<String, Object>) parameters.get("AuthorizationHeader")).get("schema")).get("pattern");
        assertThat(Pattern.compile(authPattern).matcher("DPoP token123").matches()).isTrue();
        assertThat(Pattern.compile(authPattern).matcher("Bearer token123").matches()).isFalse();

        String traceRegex = (String) ((Map<String, Object>)
                ((Map<String, Object>) parameters.get("TraceparentRequired")).get("schema")).get("pattern");
        Pattern tracePattern = Pattern.compile(traceRegex);
        assertThat(tracePattern.matcher(VALID_TRACEPARENT).matches()).isTrue();
        assertThat(tracePattern.matcher("00-00000000000000000000000000000000-00f067aa0ba902b7-01").matches()).isFalse();

        Map<String, Object> schemas = (Map<String, Object>) components.get("schemas");
        for (String schemaName : List.of(
                "JobOutcomesView",
                "LendingMetricsView",
                "BusinessKpiCardView",
                "LendingDashboardSummaryView",
                "WalletSummaryView",
                "WalletListResponse",
                "LoanSummaryView",
                "LoanListResponse",
                "LoanPaymentRequest",
                "LoanServicingInstallmentView",
                "LoanDetailView",
                "InstalmentScheduleItemView",
                "HitlOfferApprovalView",
                "HitlApprovalListResponse",
                "HitlOfferDecisionRequest",
                "ProblemDetail")) {
            Map<String, Object> schema = (Map<String, Object>) schemas.get(schemaName);
            assertThat(schema).as("Missing OpenAPI schema %s", schemaName).isNotNull();
            assertThat(schema.get("additionalProperties"))
                    .as("Schema %s must set additionalProperties: false", schemaName)
                    .isEqualTo(Boolean.FALSE);
        }

        // Verify HitlOfferApprovalView.traceparent has non-zero W3C pattern
        Map<String, Object> hitlProps = (Map<String, Object>)
                ((Map<String, Object>) schemas.get("HitlOfferApprovalView")).get("properties");
        String viewTracePattern = (String) ((Map<String, Object>) hitlProps.get("traceparent")).get("pattern");
        assertThat(viewTracePattern).isEqualTo(traceRegex);

        String manifest = readRepoFile("api-manifest.yaml");
        assertThat(manifest).contains("api/openapi/lending-dashboard-v1.yaml");
        assertThat(manifest).contains("lend-dashboard-ui");
    }

    @Test
    void hexagonalArchitectureBoundariesAreEnforced() {
        JavaClasses classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.loanmanagement.dashboard");

        noClasses()
                .that().resideInAPackage("..domain..")
                .should().dependOnClassesThat()
                .resideInAnyPackage(
                        "..application..",
                        "..infrastructure..",
                        "org.springframework..",
                        "com.fasterxml.jackson..",
                        "jakarta.servlet..")
                .check(classes);

        noClasses()
                .that().resideInAPackage("..application..")
                .should().dependOnClassesThat()
                .resideInAnyPackage("..infrastructure..", "org.springframework.web..", "org.springframework.security..")
                .check(classes);
    }

    private static String readRepoFile(String relativePath) throws IOException {
        Path direct = Path.of(relativePath);
        if (Files.isRegularFile(direct)) {
            return Files.readString(direct, StandardCharsets.UTF_8);
        }
        Path parent = Path.of("..").resolve(relativePath);
        return Files.readString(parent, StandardCharsets.UTF_8);
    }
}
