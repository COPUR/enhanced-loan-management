import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, "../../..");
const workflowsDir = path.join(repoRoot, ".github", "workflows");

const EXPECTED_VISIBILITY_RUNS_ON =
  "${{ github.event.repository.private && fromJSON('[\"self-hosted\",\"linux\",\"copur-free\"]') || 'ubuntu-latest' }}";
const EXPECTED_CONCURRENCY_GROUP = "${{ github.workflow }}-${{ github.ref }}";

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

function parseWorkflowSummary(content) {
  const lines = content.split(/\r?\n/);
  let topSection = null;
  const concurrency = {};
  const jobs = {};
  let currentJob = null;
  let jobIndent = null;
  let collectingRunsOnList = false;
  let runsOnIndent = 0;

  for (let i = 0; i < lines.length; i += 1) {
    const rawLine = lines[i];
    const clean = stripYamlComment(rawLine);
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
      if (topSection === "concurrency" && topMatch[2].trim().startsWith("{")) {
        const inner = topMatch[2].trim().slice(1, -1);
        for (const pair of inner.split(",")) {
          const idx = pair.indexOf(":");
          if (idx > 0) {
            const k = pair.slice(0, idx).trim();
            const v = unquote(pair.slice(idx + 1));
            concurrency[k] = v;
          }
        }
      }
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
          jobs[currentJob] = { runsOn: null };
          continue;
        }
      }

      if (currentJob && indent > jobIndent && indent <= jobIndent + 4) {
        const runsOnMatch = trimmed.match(/^runs-on\s*:\s*(.*)$/);
        if (runsOnMatch) {
          const val = runsOnMatch[1].trim();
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

function getWorkflowFiles() {
  return fs
    .readdirSync(workflowsDir)
    .filter((name) => /\.ya?ml$/i.test(name))
    .sort();
}

test("all workflows exist and use visibility-based runner selection without hardcoded runners", () => {
  const files = getWorkflowFiles();
  assert.ok(files.includes("required-gates.yml"), "expected required-gates.yml");
  assert.ok(files.includes("publication-guardrails.yml"), "expected publication-guardrails.yml");

  for (const file of files) {
    const relPath = `.github/workflows/${file}`;
    const raw = fs.readFileSync(path.join(workflowsDir, file), "utf8");
    assert.equal(
      /\bruns-on\s*:\s*['"]?(ubuntu|macos|windows)-/i.test(raw),
      false,
      `${relPath} must not hardcode GitHub-hosted runs-on labels`,
    );
    assert.equal(
      /\bruns-on\s*:\s*\[[^\]]*(self-hosted|copur-free)/i.test(raw),
      false,
      `${relPath} must not hardcode self-hosted or copur-free runs-on labels`,
    );

    const parsed = parseWorkflowSummary(raw);
    const jobEntries = Object.entries(parsed.jobs);
    assert.ok(jobEntries.length > 0, `${relPath} must define at least one job`);

    for (const [jobId, job] of jobEntries) {
      assert.equal(
        job.runsOn,
        EXPECTED_VISIBILITY_RUNS_ON,
        `${relPath} job '${jobId}' must use visibility-based runs-on expression`,
      );
    }
  }
});

test("all workflows declare concurrency with cancel-in-progress: true", () => {
  const files = getWorkflowFiles();

  for (const file of files) {
    const relPath = `.github/workflows/${file}`;
    const raw = fs.readFileSync(path.join(workflowsDir, file), "utf8");
    const parsed = parseWorkflowSummary(raw);

    assert.equal(
      parsed.concurrency.group,
      EXPECTED_CONCURRENCY_GROUP,
      `${relPath} must set concurrency.group to ${EXPECTED_CONCURRENCY_GROUP}`,
    );
    assert.equal(
      parsed.concurrency["cancel-in-progress"],
      "true",
      `${relPath} must set concurrency.cancel-in-progress: true`,
    );
  }
});

test("required-gates.yml downloads architecture-aware binaries (arm64/amd64) without hardcoded x64/amd64 URLs", () => {
  const raw = fs.readFileSync(path.join(workflowsDir, "required-gates.yml"), "utf8");
  assert.equal(/gitleaks_.*_linux_x64\.tar\.gz/.test(raw), false, "gitleaks URL must not hardcode linux_x64");
  assert.equal(/oasdiff_.*_linux_amd64\.tar\.gz/.test(raw), false, "oasdiff URL must not hardcode linux_amd64");
  assert.match(raw, /uname -m/, "required-gates.yml must detect runner architecture via uname -m");
  assert.match(raw, /aarch64\|arm64/, "required-gates.yml must support arm64 self-hosted runners");
});
