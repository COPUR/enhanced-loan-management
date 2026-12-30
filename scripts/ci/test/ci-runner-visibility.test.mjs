import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, "../../..");
const workflowsDir = path.join(repoRoot, ".github", "workflows");
const featurePath = path.join(
  repoRoot,
  "src",
  "test",
  "resources",
  "features",
  "lend",
  "ci_runner_by_repository_visibility.feature",
);

const EXPECTED_PUBLIC_RUNNER = "ubuntu-latest";
const EXPECTED_PRIVATE_RUNNERS = ["self-hosted", "linux", "copur-free"];
const EXPECTED_EXPRESSION =
  "${{ github.event.repository.private && fromJSON('[\"self-hosted\",\"linux\",\"copur-free\"]') || 'ubuntu-latest' }}";
const EXPECTED_CONCURRENCY_GROUP = "${{ github.workflow }}-${{ github.ref }}";

const LISTED_WORKFLOWS = {
  "publication-guardrails.yml": [
    "local-path-leak-check",
    "secret-pattern-scan",
    "readme-doc-link-check",
  ],
  "required-gates.yml": [
    "build",
    "test",
    "security",
    "regression",
    "cumulative-regression",
  ],
};

function stripYamlComment(line) {
  let inSingle = false;
  let inDouble = false;
  for (let i = 0; i < line.length; i += 1) {
    const ch = line[i];
    if (ch === "'" && !inDouble) {
      inSingle = !inSingle;
    } else if (ch === '"' && !inSingle && line[i - 1] !== "\\") {
      inDouble = !inDouble;
    } else if (ch === "#" && !inSingle && !inDouble && (i === 0 || /\s/.test(line[i - 1]))) {
      return line.slice(0, i);
    }
  }
  return line;
}

function unquote(value) {
  const trimmed = value.trim();
  if (
    (trimmed.startsWith('"') && trimmed.endsWith('"')) ||
    (trimmed.startsWith("'") && trimmed.endsWith("'"))
  ) {
    return trimmed.slice(1, -1);
  }
  return trimmed;
}

function parseInlineArray(raw) {
  const inner = raw.trim().slice(1, -1).trim();
  if (!inner) return [];
  return inner.split(",").map((item) => unquote(item));
}

function parseWorkflow(content) {
  const lines = content.split(/\r?\n/);
  let topSection = null;
  const concurrency = {};
  const jobs = {};
  let currentJob = null;
  let jobIndent = null;
  let collectingRunsOnList = false;
  let runsOnIndent = 0;

  for (let i = 0; i < lines.length; i += 1) {
    const clean = stripYamlComment(lines[i]);
    if (!clean.trim()) continue;

    const indent = clean.search(/\S/);
    const trimmed = clean.trim();

    if (collectingRunsOnList) {
      if (indent > runsOnIndent && trimmed.startsWith("- ")) {
        jobs[currentJob].runsOn.push(unquote(trimmed.slice(2)));
        continue;
      }
      collectingRunsOnList = false;
    }

    if (indent === 0) {
      currentJob = null;
      jobIndent = null;
      const topMatch = trimmed.match(/^([A-Za-z0-9_-]+)\s*:(.*)$/);
      topSection = topMatch ? topMatch[1] : null;
      continue;
    }

    if (topSection === "concurrency") {
      const kv = trimmed.match(/^([A-Za-z0-9_-]+)\s*:\s*(.+)$/);
      if (kv) {
        concurrency[kv[1]] = unquote(kv[2]);
      }
      continue;
    }

    if (topSection === "jobs") {
      if (jobIndent === null || indent === jobIndent) {
        const jobMatch = trimmed.match(/^([A-Za-z0-9_-]+)\s*:\s*$/);
        if (jobMatch) {
          jobIndent = indent;
          currentJob = jobMatch[1];
          jobs[currentJob] = { runsOn: null, rawRunsOn: null, name: null };
          continue;
        }
      }

      if (currentJob && indent > jobIndent && indent <= jobIndent + 4) {
        const nameMatch = trimmed.match(/^name\s*:\s*(.+)$/);
        if (nameMatch) {
          jobs[currentJob].name = unquote(nameMatch[1]);
          continue;
        }
        const runsOnMatch = trimmed.match(/^runs-on\s*:\s*(.*)$/);
        if (runsOnMatch) {
          const val = runsOnMatch[1].trim();
          jobs[currentJob].rawRunsOn = val;
          if (val.startsWith("[") && val.endsWith("]")) {
            jobs[currentJob].runsOn = parseInlineArray(val);
          } else if (val === "") {
            jobs[currentJob].runsOn = [];
            collectingRunsOnList = true;
            runsOnIndent = indent;
          } else {
            jobs[currentJob].runsOn = unquote(val);
          }
        }
      }
    }
  }

  return { concurrency, jobs };
}

function evalAtom(expr) {
  const trimmed = expr.trim();
  const fromJsonMatch = trimmed.match(/^fromJSON\(\s*'([^']*)'\s*\)$/);
  if (fromJsonMatch) {
    return JSON.parse(fromJsonMatch[1]);
  }
  const singleQuoted = trimmed.match(/^'([^']*)'$/);
  if (singleQuoted) {
    return singleQuoted[1];
  }
  throw new Error(`Unsupported GitHub Actions runs-on sub-expression: ${trimmed}`);
}

function evaluateRunsOn(runsOnValue, isPrivate) {
  if (Array.isArray(runsOnValue)) {
    return runsOnValue;
  }
  if (typeof runsOnValue !== "string") {
    throw new Error(`Unexpected runs-on value: ${String(runsOnValue)}`);
  }
  const exprMatch = runsOnValue.match(/^\$\{\{\s*(.+?)\s*\}\}$/);
  if (!exprMatch) {
    return runsOnValue;
  }
  const body = exprMatch[1];
  const ternary = body.match(/^github\.event\.repository\.private\s*&&\s*(.+?)\s*\|\|\s*(.+)$/);
  if (!ternary) {
    throw new Error(`runs-on expression must branch on github.event.repository.private: ${runsOnValue}`);
  }
  return isPrivate ? evalAtom(ternary[1]) : evalAtom(ternary[2]);
}

test("ELMS-168 Gherkin feature exists and covers public, private, and guardrail scenarios", () => {
  assert.ok(fs.existsSync(featurePath), "expected ELMS-168 Gherkin feature file");
  const text = fs.readFileSync(featurePath, "utf8");
  assert.match(text, /Feature: Select free CI runner by repository visibility/);
  assert.match(text, /publication-guardrails\.yml/);
  assert.match(text, /required-gates\.yml/);
  assert.match(text, /ubuntu-latest/);
  assert.match(text, /Scenario: Public repository routes guardrail and required-gate jobs to free ubuntu-latest/);
  assert.match(text, /Scenario: Private repository restores free self-hosted runners/);
  assert.match(text, /Scenario: Existing quality gates are preserved and no hard-coded self-hosted runner remains/);
});

test("Public repository routes all 8 jobs across both listed workflows to free ubuntu-latest without self-hosted or paid runners", () => {
  let totalJobs = 0;

  for (const [file, expectedJobIds] of Object.entries(LISTED_WORKFLOWS)) {
    const raw = fs.readFileSync(path.join(workflowsDir, file), "utf8");
    const parsed = parseWorkflow(raw);
    assert.deepEqual(
      Object.keys(parsed.jobs),
      expectedJobIds,
      `${file} job list must remain intact`,
    );

    for (const [jobId, job] of Object.entries(parsed.jobs)) {
      totalJobs += 1;
      assert.equal(
        job.runsOn,
        EXPECTED_EXPRESSION,
        `${file} job '${jobId}' must use visibility-based runs-on expression`,
      );

      const publicResolved = evaluateRunsOn(job.runsOn, false);
      assert.equal(
        publicResolved,
        EXPECTED_PUBLIC_RUNNER,
        `${file} job '${jobId}' must resolve to free ubuntu-latest when repository is public`,
      );
      assert.equal(
        Array.isArray(publicResolved),
        false,
        `${file} job '${jobId}' must not dispatch to self-hosted labels on public repos`,
      );
      assert.equal(
        /(self-hosted|copur-free|macos|windows|ubuntu-latest-)/i.test(String(publicResolved)),
        false,
        `${file} job '${jobId}' must not target self-hosted or paid runners when public`,
      );
    }
  }

  assert.equal(totalJobs, 8, "expected exactly 8 jobs across the 2 listed workflows");
});

test("Private repository restores free self-hosted linux copur-free runners across all 8 jobs", () => {
  let totalJobs = 0;

  for (const [file, expectedJobIds] of Object.entries(LISTED_WORKFLOWS)) {
    const raw = fs.readFileSync(path.join(workflowsDir, file), "utf8");
    const parsed = parseWorkflow(raw);
    assert.deepEqual(Object.keys(parsed.jobs), expectedJobIds);

    for (const [jobId, job] of Object.entries(parsed.jobs)) {
      totalJobs += 1;
      const privateResolved = evaluateRunsOn(job.runsOn, true);
      assert.deepEqual(
        privateResolved,
        EXPECTED_PRIVATE_RUNNERS,
        `${file} job '${jobId}' must restore ["self-hosted","linux","copur-free"] when repository is private`,
      );
    }
  }

  assert.equal(totalJobs, 8, "expected exactly 8 jobs across the 2 listed workflows");
});

test("Zero hard-coded self-hosted, copur-free, or ubuntu-latest runs-on entries remain in either listed workflow", () => {
  for (const file of Object.keys(LISTED_WORKFLOWS)) {
    const raw = fs.readFileSync(path.join(workflowsDir, file), "utf8");
    const runsOnLines = raw
      .split(/\r?\n/)
      .map((line) => stripYamlComment(line).trim())
      .filter((line) => /^runs-on\s*:/.test(line));

    assert.equal(
      runsOnLines.length,
      LISTED_WORKFLOWS[file].length,
      `${file} must have one runs-on declaration per job`,
    );

    for (const line of runsOnLines) {
      assert.match(
        line,
        /^runs-on:\s*\$\{\{\s*github\.event\.repository\.private\s*&&/,
        `${file} contains a hard-coded runs-on line instead of visibility expression: ${line}`,
      );
      assert.equal(
        /^runs-on:\s*\[/.test(line),
        false,
        `${file} must not hard-code an array runs-on: ${line}`,
      );
      assert.equal(
        /^runs-on:\s*['"]?(ubuntu|macos|windows)-/i.test(line),
        false,
        `${file} must not hard-code a hosted runner: ${line}`,
      );
    }
  }
});

test("All existing quality gates, required checks, concurrency settings, coverage threshold, and security scans remain intact", () => {
  for (const file of Object.keys(LISTED_WORKFLOWS)) {
    const raw = fs.readFileSync(path.join(workflowsDir, file), "utf8");
    const parsed = parseWorkflow(raw);
    assert.equal(parsed.concurrency.group, EXPECTED_CONCURRENCY_GROUP);
    assert.equal(parsed.concurrency["cancel-in-progress"], "true");
  }

  const requiredGatesRaw = fs.readFileSync(path.join(workflowsDir, "required-gates.yml"), "utf8");
  const requiredGates = parseWorkflow(requiredGatesRaw);

  assert.equal(requiredGates.jobs.build.name, "ci/build");
  assert.equal(requiredGates.jobs.test.name, "ci/test");
  assert.equal(requiredGates.jobs.security.name, "ci/security");
  assert.equal(requiredGates.jobs.regression.name, "ci/regression");
  assert.equal(requiredGates.jobs["cumulative-regression"].name, "ci/cumulative-regression");

  assert.match(requiredGatesRaw, /if pct < 85\.0:/, "85% JaCoCo line coverage gate must remain intact");
  assert.match(requiredGatesRaw, /min-coverage:\s*\$\{\{\s*steps\.module_tests\.outputs\.has_modules == 'true' && '85' \|\| ''\s*\}\}/);
  assert.match(requiredGatesRaw, /gitleaks git --no-banner --redact/);
  assert.match(requiredGatesRaw, /gitleaks detect --source/);
  assert.match(requiredGatesRaw, /gherkin-lint@4\.2\.4/);
  assert.match(requiredGatesRaw, /:lend-acceptance-tests:test/);
  assert.match(requiredGatesRaw, /:lend-acceptance-tests:check/);
  assert.match(requiredGatesRaw, /regression\/MVP-4\.manifest/);
  assert.match(requiredGatesRaw, /docs\/evidence\/lend-proof\/\.eval\.sha256/);
  assert.match(requiredGatesRaw, /scripts\/ci\/test\/workflow-runners\.test\.mjs/);
  assert.match(requiredGatesRaw, /scripts\/ci\/test\/ci-runner-visibility\.test\.mjs/);

  const guardrailsRaw = fs.readFileSync(path.join(workflowsDir, "publication-guardrails.yml"), "utf8");
  assert.match(guardrailsRaw, /Detect local path or identity leakage/);
  assert.match(guardrailsRaw, /Scan secret-like patterns/);
  assert.match(guardrailsRaw, /Validate changed README local links/);
});
