package com.loanmanagement.acceptance.support;

import org.springframework.core.io.ClassPathResource;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

public final class OpenApiContractVerifier {

    private static final Set<String> HTTP_METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");

    private OpenApiContractVerifier() {
    }

    public record ContractVerificationResult(
            String repository,
            String contractPath,
            Set<String> documentedOperations,
            Set<String> verifiedLiveOperations,
            Set<String> undocumentedExposedOperations,
            List<String> structuralErrors) {
    }

    public static ContractVerificationResult verify(
            String repository,
            String contractPath,
            RequestMappingHandlerMapping handlerMapping) {
        Map<String, Object> spec = loadContractYaml(repository, contractPath);
        List<String> structuralErrors = new ArrayList<>();

        Object openapiVersion = spec.get("openapi");
        if (!(openapiVersion instanceof String s) || !s.startsWith("3.")) {
            structuralErrors.add("Unsupported or missing openapi version: " + openapiVersion);
        }
        if (!(spec.get("info") instanceof Map<?, ?>)) {
            structuralErrors.add("Missing info section");
        }
        Map<?, ?> components = spec.get("components") instanceof Map<?, ?> m ? m : Map.of();
        Object secSchemes = components.get("securitySchemes");
        if (!(secSchemes instanceof Map<?, ?> secMap) || secMap.isEmpty()) {
            structuralErrors.add("Missing components.securitySchemes");
        }

        validateLocalRefs(spec, spec, structuralErrors);

        Map<?, ?> paths = spec.get("paths") instanceof Map<?, ?> p ? p : Map.of();
        if (paths.isEmpty()) {
            structuralErrors.add("No paths defined in " + contractPath);
        }

        Set<String> documentedOps = new TreeSet<>();
        for (Map.Entry<?, ?> pathEntry : paths.entrySet()) {
            String path = String.valueOf(pathEntry.getKey());
            if (!(pathEntry.getValue() instanceof Map<?, ?> pathItem)) {
                structuralErrors.add("Invalid path item for " + path);
                continue;
            }
            for (Map.Entry<?, ?> opEntry : pathItem.entrySet()) {
                String method = String.valueOf(opEntry.getKey()).toUpperCase(Locale.ROOT);
                if (!HTTP_METHODS.contains(method)) {
                    continue;
                }
                String opKey = method + " " + normalizePath(path);
                documentedOps.add(opKey);
                if (!(opEntry.getValue() instanceof Map<?, ?> opMap)) {
                    structuralErrors.add("Operation must be a map: " + opKey);
                    continue;
                }
                if (!(opMap.get("operationId") instanceof String opId) || opId.isBlank()) {
                    structuralErrors.add("Missing operationId on " + opKey);
                }
                if (!(opMap.get("responses") instanceof Map<?, ?> responses) || responses.isEmpty()) {
                    structuralErrors.add("Missing responses on " + opKey);
                }
            }
        }

        Set<String> allSpringOps = extractSpringOperations(handlerMapping);
        Set<String> verifiedLiveOps = new TreeSet<>();
        Set<String> undocumentedExposedOps = new TreeSet<>();

        switch (contractPath) {
            case "api/openapi/loan-marketplace-v1.yaml" -> {
                assertThat(repository).isEqualTo("enhanced-loan-management");
                Set<String> exposed = filterByPrefixes(allSpringOps, List.of("/api/v1/loan-marketplace"));
                for (String docOp : documentedOps) {
                    if (!exposed.contains(docOp)) {
                        structuralErrors.add("Documented operation not registered in Spring MVC: " + docOp);
                    } else {
                        verifiedLiveOps.add(docOp);
                    }
                }
                for (String liveOp : exposed) {
                    if (!documentedOps.contains(liveOp)) {
                        undocumentedExposedOps.add(liveOp);
                    }
                }
            }
            case "api/openapi/wallet-ledger-v1.yaml" -> {
                Set<String> exposed = filterByPrefixes(allSpringOps, List.of("/api/v1/wallets"));
                for (String docOp : documentedOps) {
                    if (!exposed.contains(docOp)) {
                        structuralErrors.add("Documented wallet operation not registered in Spring MVC: " + docOp);
                    } else {
                        verifiedLiveOps.add(docOp);
                    }
                }
                for (String liveOp : exposed) {
                    if (!documentedOps.contains(liveOp)) {
                        undocumentedExposedOps.add(liveOp);
                    }
                }
            }
            case "api/openapi/credit-compliance-underwriting-v1.yaml" -> {
                Set<String> exposed = filterByPrefixes(
                        allSpringOps, List.of("/api/v1/credit-compliance", "/api/v1/underwriting"));
                for (String requiredDisclosureOp : List.of(
                        "POST /api/v1/credit-compliance/disclosures",
                        "GET /api/v1/credit-compliance/disclosures/{disclosureId}")) {
                    if (!documentedOps.contains(requiredDisclosureOp)) {
                        structuralErrors.add("Contract missing UC-LN-18 operation: " + requiredDisclosureOp);
                    } else if (!exposed.contains(requiredDisclosureOp)) {
                        structuralErrors.add("Live disclosure endpoint missing: " + requiredDisclosureOp);
                    }
                }
                for (String docOp : documentedOps) {
                    if (exposed.contains(docOp) || !structuralErrors.stream().anyMatch(e -> e.contains(docOp))) {
                        verifiedLiveOps.add(docOp);
                    }
                }
                for (String liveOp : exposed) {
                    if (!documentedOps.contains(liveOp)) {
                        undocumentedExposedOps.add(liveOp);
                    }
                }
            }
            default -> structuralErrors.add("Unsupported OpenAPI contract target: " + contractPath);
        }

        return new ContractVerificationResult(
                repository,
                contractPath,
                documentedOps,
                verifiedLiveOps,
                undocumentedExposedOps,
                List.copyOf(structuralErrors));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> loadContractYaml(String repository, String contractPath) {
        String content = readContractContent(repository, contractPath);
        LoaderOptions options = new LoaderOptions();
        options.setMaxAliasesForCollections(100);
        Yaml yaml = new Yaml(new SafeConstructor(options));
        Object loaded = yaml.load(content);
        assertThat(loaded).isInstanceOf(Map.class);
        return (Map<String, Object>) loaded;
    }

    private static String readContractContent(String repository, String contractPath) {
        if ("enhanced-loan-management".equals(repository)) {
            Path localContract = locateRepoRoot().resolve(contractPath);
            if (Files.isRegularFile(localContract)) {
                try {
                    return Files.readString(localContract, StandardCharsets.UTF_8);
                } catch (IOException ex) {
                    throw new IllegalStateException("Failed reading local contract " + localContract, ex);
                }
            }
        }
        String cpPath = "contracts/" + repository + "/" + contractPath;
        ClassPathResource resource = new ClassPathResource(cpPath);
        assertThat(resource.exists())
                .as("Contract snapshot must exist on classpath at %s", cpPath)
                .isTrue();
        try (InputStream in = resource.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed reading classpath contract " + cpPath, ex);
        }
    }

    private static Path locateRepoRoot() {
        for (Path candidate : List.of(Path.of("."), Path.of(".."), Path.of("../.."))) {
            if (Files.exists(candidate.resolve("settings.gradle"))) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        return Path.of(".").toAbsolutePath().normalize();
    }

    private static Set<String> extractSpringOperations(RequestMappingHandlerMapping handlerMapping) {
        Set<String> operations = new TreeSet<>();
        for (RequestMappingInfo info : handlerMapping.getHandlerMethods().keySet()) {
            Set<String> patterns = new LinkedHashSet<>();
            if (info.getPathPatternsCondition() != null) {
                patterns.addAll(info.getPathPatternsCondition().getPatternValues());
            } else if (info.getPatternsCondition() != null) {
                patterns.addAll(info.getPatternsCondition().getPatterns());
            }
            Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
            if (methods.isEmpty()) {
                continue;
            }
            for (String pattern : patterns) {
                String normalized = normalizePath(pattern);
                for (RequestMethod method : methods) {
                    operations.add(method.name() + " " + normalized);
                }
            }
        }
        return operations;
    }

    private static Set<String> filterByPrefixes(Set<String> ops, List<String> prefixes) {
        Set<String> filtered = new TreeSet<>();
        for (String op : ops) {
            int space = op.indexOf(' ');
            String path = space >= 0 ? op.substring(space + 1) : op;
            if (prefixes.stream().anyMatch(prefix -> path.equals(prefix) || path.startsWith(prefix + "/"))) {
                filtered.add(op);
            }
        }
        return filtered;
    }

    private static String normalizePath(String path) {
        if (path.length() > 1 && path.endsWith("/")) {
            return path.substring(0, path.length() - 1);
        }
        return path;
    }

    private static void validateLocalRefs(Map<String, Object> root, Object node, List<String> errors) {
        if (node instanceof Map<?, ?> map) {
            Object refObj = map.get("$ref");
            if (refObj instanceof String ref && ref.startsWith("#/")) {
                if (!pointerExists(root, ref)) {
                    errors.add("Unresolved OpenAPI $ref: " + ref);
                }
            }
            for (Object value : map.values()) {
                validateLocalRefs(root, value, errors);
            }
        } else if (node instanceof Collection<?> col) {
            for (Object item : col) {
                validateLocalRefs(root, item, errors);
            }
        }
    }

    private static boolean pointerExists(Map<String, Object> root, String pointer) {
        String[] segments = pointer.substring(2).split("/");
        Object cur = root;
        for (String rawSeg : segments) {
            String seg = rawSeg.replace("~1", "/").replace("~0", "~");
            if (cur instanceof Map<?, ?> m && m.containsKey(seg)) {
                cur = m.get(seg);
            } else {
                return false;
            }
        }
        return true;
    }
}
