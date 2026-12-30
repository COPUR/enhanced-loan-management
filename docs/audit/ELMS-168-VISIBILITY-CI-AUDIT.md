# ELMS-168 Visibility-Based Free CI Runner Selection Audit & Governance Record

- **Card**: `ELMS-168` (`KaneoTaskId: d0akzji4t3gote4c5r33d58m`)
- **Family**: `LEND`
- **Repository**: `COPUR/enhanced-loan-management`
- **UseCaseId**: `UC-LN-01` | **FeatureSetId**: `LEND-FS-01` | **FeatureId**: `LEND-F08`
- **Gherkin**: `src/test/resources/features/lend/ci_runner_by_repository_visibility.feature`
- **COSMIC / ISO 19761 Functional Size**: `9 CFP` (`FP1=3 CFP`, `FP2=3 CFP`, `FP3=3 CFP`) | **Squad Estimate**: `2 SP`

## Summary of Change

Replaced all 8 hard-coded `runs-on: [self-hosted, linux, copur-free]` declarations across both repository workflows with the free-only, visibility-based GitHub Actions expression:

```yaml
runs-on: ${{ github.event.repository.private && fromJSON('["self-hosted","linux","copur-free"]') || 'ubuntu-latest' }}
```

### Listed Workflows Covered (8 Jobs)
1. `.github/workflows/publication-guardrails.yml` (3 jobs): `local-path-leak-check`, `secret-pattern-scan`, `readme-doc-link-check`
2. `.github/workflows/required-gates.yml` (5 jobs): `build` (`ci/build`), `test` (`ci/test`), `security` (`ci/security`), `regression` (`ci/regression`), `cumulative-regression` (`ci/cumulative-regression`)

## Security & Free-CI Isolation
- When repository visibility is **public** (`github.event.repository.private == false`), all 8 jobs execute on free standard GitHub-hosted `ubuntu-latest` runners, preventing outside/untrusted code from executing on self-hosted runners.
- When repository visibility is **private** (`github.event.repository.private == true`), all 8 jobs automatically restore free `["self-hosted", "linux", "copur-free"]` runners with zero repository variable edits and zero runner re-registrations.
- Zero paid runners, zero spending limit changes, and zero weakened/removed quality gates, coverage thresholds (`>= 85%`), security scans, or required check names.

## Red-First TDD & Locked Test Evidence
- **RED Commit**: `b468fb41d08ebe62be77eaf958b9968f9a777b50`
- **Locked Test**: `scripts/ci/test/ci-runner-visibility.test.mjs` (`chmod 444`, immutable after RED commit)
- **Locked Test SHA-256**: `4fe35d11904f347152073443ac872464843186ff7095f4b07e20f9ea75491f4d`
- **RED Result**: `node --test scripts/ci/test/ci-runner-visibility.test.mjs` failed (`2 pass, 3 fail`, exit code `1`) on `main` head `91ae106fd9d00c1d713b63161a4a3cc72a81331b` due to hard-coded `[self-hosted, linux, copur-free]` entries.
- **GREEN Result**: `node --test scripts/ci/test/workflow-runners.test.mjs scripts/ci/test/ci-runner-visibility.test.mjs` passed (`8/8` tests, `0` failed, `0` skipped).

## Dependency & Feature-Adoption Gate (RULE-GATE-04)
- No application, build, container, or GitHub Action dependency versions were added, upgraded, or downgraded in this change. No new feature adoption action is required.

## Golden Principles v4.0 & Gate B Independent Audit Scorecard (ELMS-178 Rework, PR #58)
- **Rework Card**: `ELMS-178` (`TaskId: in03zv0ri17wrb44fygquv8q`)
- **Base Alignment**: Branch `feat/elms_168-visibility-based-ci` descends linearly from `origin/main` (`91ae106fd9d00c1d713b63161a4a3cc72a81331b`) with `mergeable: true`, zero conflicts, and no force-push.
- **Open BLOCKERs**: `0` | **Open CRITICALs**: `0`
- **`[PASS][CI-FREE]` Free-Only Visibility-Based Runner Selection**: Public repository executes all 8 jobs on free standard GitHub-hosted `ubuntu-latest`; private repository restores free `["self-hosted","linux","copur-free"]` with zero repository variable or runner registration edits.
- **`[PASS][SEC-ISOLATION]` Self-Hosted Runner Isolation**: Outside/untrusted PR code on public repositories never runs on self-hosted runners.
- **`[PASS][GP-GATES]` Zero Weakened Gates**: All 8 required check names, `concurrency.cancel-in-progress: true`, `>= 85%` JaCoCo LINE thresholds, `gitleaks`, `gherkin-lint@4.2.4`, `.eval.sha256` lock verification (`11/11 OK`), and cumulative regression suites remain intact.
- **`[PASS][ANON]` Strict Anonymity & Hygiene**: `owner` and delivery roles only; `0` local path/identity leaks; `gitleaks` `0` leaks.

### Measured Unfiltered 5-Module JaCoCo LINE Coverage (>= 85.00% Gate, zero exclusions)
- `loan-marketplace`: `91.36%` (`1005/1100`)
- `lending-runtime`: `89.56%` (`1416/1581`)
- `merchant-bnpl`: `89.51%` (`1101/1230`)
- `lend-acceptance-tests`: `87.71%` (`564/643`)
- `lending-dashboard`: `87.30%` (`763/874`)
- **Bundle-wide**: `89.33%` (`4849/5428`)
- **Active Tests**: `105/105` Gradle JUnit & Cucumber tests PASS (`33/33` active Cucumber scenarios PASS) + `8/8` Node CI contract tests PASS (`workflow-runners.test.mjs` `3/3` + locked `ci-runner-visibility.test.mjs` `5/5`, sha256 `4fe35d11904f347152073443ac872464843186ff7095f4b07e20f9ea75491f4d` byte-identical); `0` tests deleted, skipped, or weakened.

### Manifest & Attached Debt Disposition
- `regression/MVP-4.manifest` updated with all 3 `ci_runner_by_repository_visibility.feature` scenarios and `CI-RUNNER-VISIBILITY` locked suite (`70` `| PASS` entries; `MVP-2.manifest` `51` PASS; `MVP-3.manifest` `56` PASS).
- Attached debt IDs `DEBT-LEND-60CA26DD` (`gate_b:independent_audit_missing`), `DEBT-LEND-A20F6A80` (`gate_b:coverage_below_85`), and `DEBT-LEND-841E5CF4` (`gate_b:manifest_broken`) reference independent PR `#39` (handled on PR `#39`); all corresponding Gate B controls for PR `#58` (independent audit, measured unfiltered coverage `>= 85%`, verified manifest, `0` open BLOCKERs, and live 8/8 CI green) are verified and cleared in place for `owner` review.
