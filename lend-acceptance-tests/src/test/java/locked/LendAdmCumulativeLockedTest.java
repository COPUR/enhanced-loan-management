package locked;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class LendAdmCumulativeLockedTest {

    @Test
    void acceptanceSuiteConfigDoesNotExcludeAdmTagsAndIncludesNewFeature() throws IOException {
        Path root = locateRepoRoot();
        Path propsPath = root.resolve("lend-acceptance-tests").resolve("src").resolve("test")
                .resolve("resources").resolve("junit-platform.properties");
        assertTrue(Files.isRegularFile(propsPath), "Missing junit-platform.properties");
        String props = Files.readString(propsPath, StandardCharsets.UTF_8);

        assertFalse(
                containsAdmOrGapExclusion(props),
                "junit-platform.properties must not exclude @adm-* or @gap tags");
        assertFalse(props.contains("dry-run"), "junit-platform.properties must not enable dry-run");

        Path newFeature = root.resolve("src").resolve("test").resolve("resources")
                .resolve("features").resolve("lend").resolve("adm")
                .resolve("17_lend_adm_cumulative_no_skips.feature");
        assertTrue(
                Files.isRegularFile(newFeature),
                "Missing required feature 17_lend_adm_cumulative_no_skips.feature");
        List<ScenarioExecution> newScenarios = parseFeatureExecutions(newFeature);
        assertFalse(
                newScenarios.isEmpty(),
                "17_lend_adm_cumulative_no_skips.feature must define at least one scenario");

        String propTagExpr = extractPropertyValue(props, "cucumber.filter.tags");
        List<ScenarioExecution> allExecutions = loadAllLendScenarioExecutions(root);
        assertTrue(
                allExecutions.size() >= 47,
                "Expected at least 47 scenario executions across LEND features, found " + allExecutions.size());

        for (ScenarioExecution sc : allExecutions) {
            assertTrue(
                    evaluateTagExpression(propTagExpr, sc.tags),
                    "junit-platform.properties filter excludes scenario: " + sc.label);
        }
    }

    @Test
    void requiredGatesWorkflowRunsAllAdmScenariosWithoutExclusion() throws IOException {
        Path root = locateRepoRoot();
        Path wfPath = root.resolve(".github").resolve("workflows").resolve("required-gates.yml");
        String activeYaml = extractActiveYamlLines(Files.readString(wfPath, StandardCharsets.UTF_8));

        List<String> cumulativeLines = new ArrayList<>();
        for (String line : activeYaml.split("\\R")) {
            if (line.contains(":lend-acceptance-tests:check")) {
                cumulativeLines.add(line.trim());
            }
        }
        assertTrue(
                cumulativeLines.size() >= 2,
                "Expected :lend-acceptance-tests:check in both regression and cumulative-regression jobs");

        List<ScenarioExecution> allExecutions = loadAllLendScenarioExecutions(root);
        for (String cmd : cumulativeLines) {
            assertFalse(
                    containsAdmOrGapExclusion(cmd),
                    "required-gates.yml cumulative command still excludes ADM tags: " + cmd);
            assertFalse(cmd.contains("dry-run"), "required-gates.yml must not run Cucumber in dry-run mode");
            String tagExpr = extractCliTagFilter(cmd);
            if (!tagExpr.isEmpty()) {
                for (ScenarioExecution sc : allExecutions) {
                    assertTrue(
                            evaluateTagExpression(tagExpr, sc.tags),
                            "required-gates.yml filter '" + tagExpr + "' excludes scenario: " + sc.label);
                }
            }
        }
    }

    @Test
    void stepDefinitionsCoverAllAdmScenarioStepsWithoutSkips() throws IOException {
        Path root = locateRepoRoot();
        Path stepsDir = root.resolve("lend-acceptance-tests").resolve("src").resolve("test")
                .resolve("java").resolve("com").resolve("loanmanagement")
                .resolve("acceptance").resolve("steps");
        assertTrue(Files.isDirectory(stepsDir), "Missing acceptance steps package directory");

        List<Pattern> stepPatterns = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(stepsDir)) {
            List<Path> files = walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .toList();
            for (Path jf : files) {
                String clean = stripJavaComments(Files.readString(jf, StandardCharsets.UTF_8));
                assertFalse(
                        clean.contains("Assumptions.assume")
                                || clean.contains("PendingException")
                                || clean.contains("TestAbortedException")
                                || clean.contains("@Disabled"),
                        jf.getFileName() + " must not skip or abort scenarios");
                stepPatterns.addAll(extractCucumberStepPatterns(clean));
            }
        }

        Path admDir = root.resolve("src").resolve("test").resolve("resources")
                .resolve("features").resolve("lend").resolve("adm");
        List<Path> admFeatures = List.of(
                admDir.resolve("01_adm_b_c_business_and_information.feature"),
                admDir.resolve("02_adm_d_g_technology_and_governance.feature")
        );

        List<String> unmatched = new ArrayList<>();
        for (Path feat : admFeatures) {
            for (ScenarioExecution ex : parseFeatureExecutions(feat)) {
                for (String step : ex.steps) {
                    if (!matchesAnyPattern(step, stepPatterns)) {
                        unmatched.add(feat.getFileName() + " :: " + step);
                    }
                }
            }
        }
        assertTrue(
                unmatched.isEmpty(),
                "Missing step definitions for ADM steps: " + unmatched);
    }

    @Test
    void ciGateFailsWhenAnyScenarioIsSkippedPendingUndefinedOrNotExecuted() throws IOException {
        Path root = locateRepoRoot();
        String activeYaml = extractActiveYamlLines(
                Files.readString(root.resolve(".github").resolve("workflows").resolve("required-gates.yml"),
                        StandardCharsets.UTF_8));
        String acceptanceGradle = stripJavaComments(
                Files.readString(root.resolve("lend-acceptance-tests").resolve("build.gradle"),
                        StandardCharsets.UTF_8));

        StringBuilder surface = new StringBuilder(activeYaml).append('\n').append(acceptanceGradle);
        for (Path dir : List.of(root.resolve("tools"), root.resolve("scripts"))) {
            if (Files.isDirectory(dir)) {
                try (Stream<Path> walk = Files.walk(dir)) {
                    for (Path f : walk.filter(Files::isRegularFile).toList()) {
                        String base = f.getFileName().toString();
                        if (activeYaml.contains(base) && !base.equals("score.py")) {
                            surface.append('\n').append(Files.readString(f, StandardCharsets.UTF_8));
                        }
                    }
                }
            }
        }

        String gateText = surface.toString();
        boolean checksCucumberReport = gateText.contains("cucumber.json") || gateText.contains("cucumber-junit.xml");
        boolean rejectsSkipped = gateText.contains("skipped")
                && gateText.contains("pending")
                && gateText.contains("undefined");
        boolean enforcesMinimumExecuted = gateText.contains(">= 46")
                || gateText.contains(">= 47")
                || gateText.contains("< 46")
                || gateText.contains("< 47")
                || gateText.contains("expected_scenarios")
                || gateText.contains("total_scenarios");

        assertTrue(
                checksCucumberReport && rejectsSkipped && enforcesMinimumExecuted,
                "CI gate must inspect Cucumber report and fail on skipped, pending, undefined, or unexecuted steps");
    }

    @Test
    void mvp4ManifestListsAllAdmScenariosAndLockedTestAsPass() throws IOException {
        Path root = locateRepoRoot();
        String manifest = Files.readString(
                root.resolve("regression").resolve("MVP-4.manifest"), StandardCharsets.UTF_8);

        assertFalse(
                manifest.contains("FROZEN_SKIP") || manifest.contains("| SKIP") || manifest.contains("| FAIL"),
                "MVP-4.manifest must not contain skipped or failed entries");

        List<String> passLines = manifest.lines()
                .map(String::trim)
                .filter(l -> !l.isEmpty() && !l.startsWith("#") && l.endsWith("| PASS"))
                .toList();

        long adm01Count = passLines.stream()
                .filter(l -> l.contains("01_adm_b_c_business_and_information.feature"))
                .count();
        long adm02Count = passLines.stream()
                .filter(l -> l.contains("02_adm_d_g_technology_and_governance.feature"))
                .count();
        long adm17Count = passLines.stream()
                .filter(l -> l.contains("17_lend_adm_cumulative_no_skips.feature"))
                .count();
        long totalFeaturePass = passLines.stream()
                .filter(l -> l.contains(".feature"))
                .count();

        assertTrue(
                adm01Count >= 5,
                "MVP-4.manifest must list all 5 scenarios of 01_adm_b_c_business_and_information.feature as PASS");
        assertTrue(
                adm02Count >= 11,
                "MVP-4.manifest must list all 11 scenario executions of 02_adm_d_g_technology_and_governance.feature");
        assertTrue(
                adm17Count >= 1,
                "MVP-4.manifest must list 17_lend_adm_cumulative_no_skips.feature as PASS");
        assertTrue(
                totalFeaturePass >= 47,
                "Expected at least 47 Cucumber feature scenario PASS lines in MVP-4.manifest, found "
                        + totalFeaturePass);
        assertTrue(
                passLines.stream().anyMatch(l -> l.contains("LendAdmCumulativeLockedTest")),
                "MVP-4.manifest must list LendAdmCumulativeLockedTest with PASS");
    }

    private static Path locateRepoRoot() throws IOException {
        Path cur = Path.of("").toAbsolutePath().normalize();
        while (cur != null) {
            if (Files.isRegularFile(cur.resolve("settings.gradle"))
                    && Files.isDirectory(cur.resolve("lend-acceptance-tests"))
                    && Files.isDirectory(cur.resolve("regression"))) {
                return cur;
            }
            cur = cur.getParent();
        }
        throw new IOException("Unable to locate LEND repository root");
    }

    private static boolean containsAdmOrGapExclusion(String text) {
        Pattern pat = Pattern.compile("(?i)\\bnot\\s*\\(?\\s*@adm|\\bnot\\s+@gap");
        return pat.matcher(text).find();
    }

    private static String extractPropertyValue(String props, String key) {
        for (String line : props.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.startsWith("#") && trimmed.startsWith(key + "=")) {
                return trimmed.substring((key + "=").length()).trim();
            }
        }
        return "";
    }

    private static String extractCliTagFilter(String cmd) {
        Matcher single = Pattern.compile("-Dcucumber\\.filter\\.tags='([^']+)'").matcher(cmd);
        if (single.find()) {
            return single.group(1);
        }
        Matcher dbl = Pattern.compile("-Dcucumber\\.filter\\.tags=\"([^\"]+)\"").matcher(cmd);
        if (dbl.find()) {
            return dbl.group(1);
        }
        Matcher bare = Pattern.compile("-Dcucumber\\.filter\\.tags=([^\\s]+)").matcher(cmd);
        if (bare.find()) {
            return bare.group(1);
        }
        return "";
    }

    private static List<ScenarioExecution> loadAllLendScenarioExecutions(Path root) throws IOException {
        Path lendDir = root.resolve("src").resolve("test").resolve("resources")
                .resolve("features").resolve("lend");
        List<ScenarioExecution> all = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(lendDir)) {
            List<Path> features = walk.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".feature"))
                    .sorted()
                    .toList();
            for (Path f : features) {
                all.addAll(parseFeatureExecutions(f));
            }
        }
        return all;
    }

    private static List<ScenarioExecution> parseFeatureExecutions(Path featureFile) throws IOException {
        List<String> lines = Files.readAllLines(featureFile, StandardCharsets.UTF_8);
        List<String> featureTags = new ArrayList<>();
        List<String> pendingTags = new ArrayList<>();
        List<String> backgroundSteps = new ArrayList<>();
        boolean inBackground = false;
        boolean seenFeature = false;

        List<RawScenario> rawScenarios = new ArrayList<>();
        RawScenario current = null;

        for (String raw : lines) {
            String trimmed = raw.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            if (trimmed.startsWith("@")) {
                Matcher m = Pattern.compile("@[A-Za-z0-9_.:/-]+").matcher(trimmed);
                while (m.find()) {
                    pendingTags.add(m.group());
                }
                continue;
            }
            if (trimmed.startsWith("Feature:")) {
                seenFeature = true;
                featureTags = new ArrayList<>(pendingTags);
                pendingTags.clear();
                continue;
            }
            if (trimmed.startsWith("Background:")) {
                inBackground = true;
                current = null;
                pendingTags.clear();
                continue;
            }
            if (seenFeature && (trimmed.startsWith("Scenario:") || trimmed.startsWith("Scenario Outline:"))) {
                inBackground = false;
                boolean outline = trimmed.startsWith("Scenario Outline:");
                String name = trimmed.substring(trimmed.indexOf(':') + 1).trim();
                List<String> baseTags = new ArrayList<>(featureTags);
                baseTags.addAll(pendingTags);
                pendingTags.clear();
                current = new RawScenario(name, outline, baseTags, new ArrayList<>(backgroundSteps));
                rawScenarios.add(current);
                continue;
            }
            if (trimmed.startsWith("Examples:") && current != null) {
                current.exampleBlocks.add(new ExampleBlock(new ArrayList<>(pendingTags)));
                pendingTags.clear();
                continue;
            }
            if (trimmed.startsWith("|") && current != null && !current.exampleBlocks.isEmpty()) {
                ExampleBlock block = current.exampleBlocks.get(current.exampleBlocks.size() - 1);
                List<String> cells = parseTableCells(trimmed);
                if (block.headers == null) {
                    block.headers = cells;
                } else {
                    block.rows.add(cells);
                }
                continue;
            }
            if (isStepLine(trimmed)) {
                String step = stripStepKeyword(trimmed);
                if (inBackground) {
                    backgroundSteps.add(step);
                } else if (current != null) {
                    current.steps.add(step);
                }
                continue;
            }
            pendingTags.clear();
        }

        List<ScenarioExecution> executions = new ArrayList<>();
        String baseName = featureFile.getFileName().toString();
        for (RawScenario rs : rawScenarios) {
            if (!rs.outline || rs.exampleBlocks.isEmpty()) {
                executions.add(new ScenarioExecution(
                        baseName + " :: " + rs.name,
                        new HashSet<>(rs.baseTags),
                        rs.steps));
            } else {
                int idx = 1;
                for (ExampleBlock block : rs.exampleBlocks) {
                    for (List<String> row : block.rows) {
                        Set<String> tags = new HashSet<>(rs.baseTags);
                        tags.addAll(block.tags);
                        List<String> resolvedSteps = new ArrayList<>();
                        for (String st : rs.steps) {
                            String resolved = st;
                            if (block.headers != null) {
                                for (int c = 0; c < Math.min(block.headers.size(), row.size()); c += 1) {
                                    resolved = resolved.replace("<" + block.headers.get(c) + ">", row.get(c));
                                }
                            }
                            resolvedSteps.add(resolved);
                        }
                        executions.add(new ScenarioExecution(
                                baseName + " :: " + rs.name + " #" + idx,
                                tags,
                                resolvedSteps));
                        idx += 1;
                    }
                }
            }
        }
        return executions;
    }

    private static List<String> parseTableCells(String row) {
        String inner = row.trim();
        if (inner.startsWith("|")) {
            inner = inner.substring(1);
        }
        if (inner.endsWith("|")) {
            inner = inner.substring(0, inner.length() - 1);
        }
        String[] parts = inner.split("\\|", -1);
        List<String> cells = new ArrayList<>(parts.length);
        for (String p : parts) {
            cells.add(p.trim());
        }
        return cells;
    }

    private static boolean evaluateTagExpression(String expr, Set<String> tags) {
        if (expr == null || expr.isBlank()) {
            return true;
        }
        List<String> tokens = tokenizeTagExpr(expr);
        int[] pos = new int[] {0};
        return parseOr(tokens, pos, tags);
    }

    private static List<String> tokenizeTagExpr(String expr) {
        List<String> tokens = new ArrayList<>();
        int i = 0;
        while (i < expr.length()) {
            char c = expr.charAt(i);
            if (Character.isWhitespace(c)) {
                i += 1;
            } else if (c == '(' || c == ')') {
                tokens.add(String.valueOf(c));
                i += 1;
            } else if (c == '@') {
                int end = i + 1;
                while (end < expr.length()
                        && !Character.isWhitespace(expr.charAt(end))
                        && expr.charAt(end) != '('
                        && expr.charAt(end) != ')') {
                    end += 1;
                }
                tokens.add(expr.substring(i, end));
                i = end;
            } else {
                int end = i;
                while (end < expr.length()
                        && !Character.isWhitespace(expr.charAt(end))
                        && expr.charAt(end) != '('
                        && expr.charAt(end) != ')') {
                    end += 1;
                }
                tokens.add(expr.substring(i, end).toLowerCase());
                i = end;
            }
        }
        return tokens;
    }

    private static boolean parseOr(List<String> tokens, int[] pos, Set<String> tags) {
        boolean left = parseAnd(tokens, pos, tags);
        while (pos[0] < tokens.size() && "or".equals(tokens.get(pos[0]))) {
            pos[0] += 1;
            boolean right = parseAnd(tokens, pos, tags);
            left = left || right;
        }
        return left;
    }

    private static boolean parseAnd(List<String> tokens, int[] pos, Set<String> tags) {
        boolean left = parseNot(tokens, pos, tags);
        while (pos[0] < tokens.size() && "and".equals(tokens.get(pos[0]))) {
            pos[0] += 1;
            boolean right = parseNot(tokens, pos, tags);
            left = left && right;
        }
        return left;
    }

    private static boolean parseNot(List<String> tokens, int[] pos, Set<String> tags) {
        if (pos[0] < tokens.size() && "not".equals(tokens.get(pos[0]))) {
            pos[0] += 1;
            return !parseNot(tokens, pos, tags);
        }
        return parseAtom(tokens, pos, tags);
    }

    private static boolean parseAtom(List<String> tokens, int[] pos, Set<String> tags) {
        String tok = tokens.get(pos[0]);
        if ("(".equals(tok)) {
            pos[0] += 1;
            boolean val = parseOr(tokens, pos, tags);
            if (pos[0] < tokens.size() && ")".equals(tokens.get(pos[0]))) {
                pos[0] += 1;
            }
            return val;
        }
        pos[0] += 1;
        String normalized = tok.startsWith("@") ? tok : "@" + tok;
        return tags.contains(normalized);
    }

    private static boolean isStepLine(String trimmed) {
        return trimmed.startsWith("Given ")
                || trimmed.startsWith("When ")
                || trimmed.startsWith("Then ")
                || trimmed.startsWith("And ")
                || trimmed.startsWith("But ");
    }

    private static String stripStepKeyword(String trimmed) {
        int idx = trimmed.indexOf(' ');
        return idx > 0 ? trimmed.substring(idx + 1).trim() : trimmed;
    }

    private static List<Pattern> extractCucumberStepPatterns(String javaSource) {
        List<Pattern> patterns = new ArrayList<>();
        Pattern ann = Pattern.compile("@(?:Given|When|Then|And|But)\\s*\\(\\s*\"((?:\\\\.|[^\"\\\\])*)\"\\s*\\)");
        Matcher matcher = ann.matcher(javaSource);
        while (matcher.find()) {
            String raw = matcher.group(1)
                    .replace("\\\"", "\"")
                    .replace("\\\\", "\\");
            patterns.add(compileCucumberOrRegex(raw));
        }
        return patterns;
    }

    private static Pattern compileCucumberOrRegex(String expr) {
        if (expr.startsWith("^") || expr.endsWith("$")) {
            return Pattern.compile(expr);
        }
        StringBuilder regex = new StringBuilder("^");
        int i = 0;
        while (i < expr.length()) {
            char ch = expr.charAt(i);
            if (ch == '{') {
                int close = expr.indexOf('}', i);
                if (close > i) {
                    String token = expr.substring(i + 1, close).trim();
                    if ("string".equals(token)) {
                        regex.append("\"[^\"]*\"");
                    } else if ("int".equals(token) || "long".equals(token)) {
                        regex.append("-?\\d+");
                    } else if ("double".equals(token) || "float".equals(token) || "bigdecimal".equals(token)) {
                        regex.append("-?\\d+(?:\\.\\d+)?");
                    } else if ("word".equals(token)) {
                        regex.append("\\S+");
                    } else {
                        regex.append(".+");
                    }
                    i = close + 1;
                    continue;
                }
            }
            if ("\\.^$|?*+()[]".indexOf(ch) >= 0) {
                regex.append('\\').append(ch);
            } else {
                regex.append(ch);
            }
            i += 1;
        }
        regex.append('$');
        return Pattern.compile(regex.toString());
    }

    private static boolean matchesAnyPattern(String stepText, List<Pattern> patterns) {
        for (Pattern pat : patterns) {
            if (pat.matcher(stepText).matches()) {
                return true;
            }
        }
        return false;
    }

    private static String stripJavaComments(String src) {
        String noBlock = src.replaceAll("(?s)/\\*.*?\\*/", "");
        return noBlock.replaceAll("(?m)^\\s*//.*$", "");
    }

    private static String extractActiveYamlLines(String yaml) {
        StringBuilder sb = new StringBuilder();
        for (String line : yaml.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    private static final class ScenarioExecution {
        private final String label;
        private final Set<String> tags;
        private final List<String> steps;

        private ScenarioExecution(String label, Set<String> tags, List<String> steps) {
            this.label = label;
            this.tags = tags;
            this.steps = steps;
        }
    }

    private static final class RawScenario {
        private final String name;
        private final boolean outline;
        private final List<String> baseTags;
        private final List<String> steps;
        private final List<ExampleBlock> exampleBlocks = new ArrayList<>();

        private RawScenario(String name, boolean outline, List<String> baseTags, List<String> steps) {
            this.name = name;
            this.outline = outline;
            this.baseTags = baseTags;
            this.steps = steps;
        }
    }

    private static final class ExampleBlock {
        private final List<String> tags;
        private List<String> headers;
        private final List<List<String>> rows = new ArrayList<>();

        private ExampleBlock(List<String> tags) {
            this.tags = tags;
        }
    }
}
